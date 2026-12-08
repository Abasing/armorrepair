package net.zaminmc.armorrepair;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemPotion;
import net.minecraft.network.play.client.C09PacketHeldItemChange;
import net.minecraft.network.play.client.C16PacketClientStatus;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.minecraftforge.client.event.ClientChatReceivedEvent;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.MouseEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.zaminmc.armorrepair.helper.BottleDropFlow;
import net.zaminmc.armorrepair.helper.DiagnoseFlow;
import net.zaminmc.armorrepair.helper.FlowInputLock;
import net.zaminmc.armorrepair.helper.FlowLockHost;
import net.zaminmc.armorrepair.helper.GuardedScreens;
import net.zaminmc.armorrepair.helper.HelperBridge;
import net.zaminmc.armorrepair.helper.InputGuard;
import net.zaminmc.armorrepair.helper.NativeFlow;
import net.zaminmc.armorrepair.helper.WinKeys;

/**
 * Client-side Forge adapter for {@link RepairBrain}.
 *
 * v4.0.0: repairs are MANUAL. This handler polls the repair keybind once
 * per client tick and hands each press to {@link RepairBrain#requestManualRepair}
 * - exactly one piece per press, most damaged first. The automatic
 * durability scan is gone.
 *
 * It still runs the two input modes (config "inputMode"):
 *
 *   exe    (default) the brain hands each repair flow to {@link NativeFlow},
 *          which drives the game through the EXTERNAL ArmorRepairHelper exe:
 *          real window input (E key, hotbar digits, chat typing, hover)
 *          posted into the MC window; the vanilla client builds every packet.
 *          The mod only READS state to verify the steps.
 *
 *   packet (legacy)  the v2.x path, kept as an emergency fallback: the mod
 *          itself performs PlayerControllerMP.windowClick swaps, C09 held
 *          changes, sendChatMessage, and the C16/C0D inventory screen
 *          session (guiAssist).
 *
 * Chat policy (v3.0.0+): the mod keeps the in-game chat CLEAN - by default
 * only short colored one-liners (success / failure / helper problems) plus
 * /armorrepair command replies appear; the full debug narrative goes to the
 * console/log via the mod logger when /armorrepair debug is on.
 */
public class ArmorRepairHandler {

    private RepairBrain brain;
    /** v4.5.0: the manual-mode profile - created once, kept across reloads. */
    private ManualProfile profile;
    private EntityPlayerSP lastPlayer;
    /** Chat lines captured since the previous tick, handed to the brain. */
    private final List<String> pendingReplies = new ArrayList<String>();

    /** v4.5.0: the macro key sent the command THIS tick (snapshot telemetry). */
    private boolean thisTickMacroPressed;

    /**
     * v4.5.0 inventory-left-open tracking: true while the FLOW is the one
     * that has the player's inventory screen open (its own openInventory
     * calls, or the helper exe's E press during a flow). ensureInventory-
     * Closed and the watchdog only ever close a screen while this is set -
     * a screen the PLAYER opened is never touched.
     */
    private boolean screenOpenByFlow;
    /** Client tick when the flow-opened screen was last seen. */
    private long screenOpenByFlowAtTick;
    /** v4.5.0: the previous tick's screen, for open/close transition logging. */
    private net.minecraft.client.gui.GuiScreen lastScreen;
    /** v4.5.0: last hurtTime, for the damage-taken markers. */
    private int lastHurtTime;

    /** Single background executor for the external-exe flows. */
    private final ExecutorService nativeExecutor =
            Executors.newSingleThreadExecutor(new java.util.concurrent.ThreadFactory() {
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ArmorRepair-Native");
                    t.setDaemon(true);
                    return t;
                }
            });
    private final AtomicReference<NativeFlow> activeFlow = new AtomicReference<NativeFlow>();
    /** The running /armorrepair diagnose flow (at most one at a time). */
    private final AtomicReference<DiagnoseFlow> activeDiagnose =
            new AtomicReference<DiagnoseFlow>();
    /** The running exe bottle drop (at most one at a time). */
    private final AtomicReference<BottleDropFlow> activeDrop =
            new AtomicReference<BottleDropFlow>();
    /** Finished native result, applied on the next client tick. */
    private volatile RepairBrain.NativeResult pendingNativeResult;
    /** Finished exe bottle-drop result, applied on the next client tick. */
    private volatile RepairBrain.NativeResult pendingDropResult;

    /** Client-tick counter for the combat-calm gate (ticksSinceCombat). */
    private long clientTicks;
    /** Last tick the player attacked, used an item or took damage. */
    private long lastCombatTick = Long.MIN_VALUE;

    public ArmorRepairHandler() {
        // v4.5.0: the brain's out-of-flow messages (recovery bookkeeping)
        // route through this handler into the logger + the debug log file
        RepairBrain.setLogSink(new RepairBrain.LogSink() {
            public void note(String message) {
                log("info", message);
            }
        });
        // v4.5.0: the profile is loaded once and REUSED on every reload - the
        // learned samples survive /armorrepair reload (and, persisted, restarts)
        this.profile = ArmorRepairConfig.loadManualProfile();
        this.brain = new RepairBrain(ArmorRepairConfig.buildSettings(), profile);
        DebugLog.log("mod", "profile loaded: " + profile.summary());
    }

    public RepairBrain getBrain() {
        return brain;
    }

    /**
     * v4.0.0 manual trigger (the keybind and /armorrepair repair both come
     * through here): pick the most damaged piece, start ONE flow, and turn
     * the pure reason codes of {@link RepairBrain#requestManualRepair} into
     * the minimal colored chat lines. "busy" and "cooldown" stay silent -
     * a hammered keybind must never flood the chat.
     *
     * @return the reason code (null = started or queued), for the command
     */
    public String triggerRepair(Minecraft mc, EntityPlayerSP player, boolean test) {
        DebugLog.log("flow", (test ? "TEST" : "repair") + " trigger: source="
                + (test ? "/armorrepair test" : "repair key/command")
                + "; mode=" + brain.getSettings().mode + "; state=" + brain.stateName());
        RepairBrain.Snapshot s = buildSnapshot(mc, player);
        RepairBrain.Output out = new OutputAdapter(mc, player);
        String reason = brain.requestManualRepair(s, out, test);
        if (reason != null) {
            String msg = RepairBrain.reasonMessage(reason);
            if (msg != null) {
                chatOnClient(mc, RepairBrain.reasonKind(reason), msg);
            }
        }
        return reason;
    }

    /**
     * /armorrepair test: one narrated diagnostic flow on the most damaged
     * piece with a PASS/FAIL verdict.
     *
     * @return the reason code (null = started or queued)
     */
    public String beginTest(Minecraft mc, EntityPlayerSP player) {
        RepairBrain.Snapshot s = buildSnapshot(mc, player);
        RepairBrain.Output out = new OutputAdapter(mc, player);
        return brain.beginTest(s, out);
    }

    /**
     * /armorrepair diagnose (v4.3.0): the SAFE cursor-only diagnostic. It
     * runs the repair flow's exact coordinate pipeline against the helmet
     * slot and reports the whole chain - WITHOUT pressing a digit, moving
     * an item or sending a command. Runs on the same single native
     * executor (so it can never interleave with a repair flow) and is
     * refused while a repair flow or another diagnose is active.
     *
     * @return the reason code (null = started)
     */
    public String beginDiagnose(Minecraft mc, EntityPlayerSP player) {
        if (!ArmorRepairConfig.exeMode() || !HelperBridge.isWindows()) {
            return "no-exe";
        }
        if (activeFlow.get() != null || activeDiagnose.get() != null) {
            return "busy";
        }
        final Minecraft fmc = mc;
        DiagnoseFlow flow = new DiagnoseFlow(5, "helmet", new DiagnoseFlow.Listener() {
            public void onDiagnoseFinished(boolean pass, List<String> summary) {
                activeDiagnose.set(null);
                chatOnClient(fmc, pass ? "success" : "fail",
                        "DIAGNOSE " + (pass ? "PASS" : "FAILED") + " - the full"
                                + " coordinate chain is in the log under [AR-DIAG]"
                                + (pass ? ": Minecraft recognizes the helmet slot as hovered"
                                        : ": the failing layer is named in the log"));
                if (!pass) {
                    chatOnClient(fmc, "info",
                            "no item was moved, no digit was pressed, no command was sent");
                }
            }
        });
        if (!activeDiagnose.compareAndSet(null, flow)) return "busy";
        nativeExecutor.execute(flow);
        return null;
    }

    /** Re-read the config file (used by /armorrepair reload). */
    public void reloadConfig() {
        RepairBrain old = brain;
        ArmorRepairConfig.load();
        this.brain = new RepairBrain(ArmorRepairConfig.buildSettings(), this.profile);
        if (old.isRuntimeEnabled() != old.getSettings().enabled) {
            this.brain.setRuntimeEnabled(old.isRuntimeEnabled());
        }
        log("info", "config reloaded: " + ArmorRepairConfig.summary());
    }

    /** The manual-mode profile (for /armorrepair profile status|reset). */
    public ManualProfile getProfile() {
        return profile;
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;

        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayerSP player = mc.thePlayer;

        if (player == null || mc.theWorld == null) {
            return; // between worlds; the brain keeps its state
        }
        clientTicks++;

        if (lastPlayer != player) {
            if (brain.isBusy()) {
                log("warn", "world/player changed during a repair flow; the flow was reset - "
                        + "if an armor piece is in your hotbar, re-equip it manually");
                DebugLog.log("flow", "world/player changed mid-flow - the recovery sweep "
                        + "will try to re-equip any stranded piece");
            }
            cancelNativeFlow();
            cancelDiagnoseFlow();
            cancelDropFlow();
            pendingNativeResult = null;
            pendingDropResult = null;
            brain.abort();
            lastPlayer = player;
            FlowInputLock.setActive(false); // never carry a lock across worlds
            screenOpenByFlow = false; // and never a flow-owned screen
            synchronized (pendingReplies) {
                pendingReplies.clear();
            }
        }

        // ---- v4.5.0: the flow input lock (with transition logging) --------
        boolean wantLock = ArmorRepairConfig.lockInputDuringFlow
                && !ArmorRepairConfig.exeMode()
                && brain.isPacketClickPhase();
        boolean lockWas = FlowInputLock.isActive();
        FlowInputLock.setActive(wantLock);
        if (FlowInputLock.isActive() != lockWas) {
            DebugLog.log("input-lock", FlowInputLock.isActive()
                    ? "ENGAGED - your keyboard and mouse are locked while the flow "
                        + "grabs the armor (state " + brain.stateName() + ")"
                    : "released - you can play freely again (state "
                        + brain.stateName() + ")");
        }
        if (FlowInputLock.isActive()) {
            FlowLockHost.tick(mc);
            FlowInputLock.checkValve();
            if (FlowInputLock.isValveReleased()) {
                DebugLog.log("input-lock", "SAFETY VALVE - the lock ran over 15s and "
                        + "released the input; the flow is likely stuck (state "
                        + brain.stateName() + ")");
            }
        }

        // ---- v4.0.0: the repair keybind ---------------------------------
        // consumePress() drains every queued press (spam protection), so a
        // hammered key triggers at most one flow - and presses that arrive
        // while a flow runs are dropped, never queued.
        // v4.1.0: with double-press safety ON (default) the first press only
        // arms the trigger - the second press within 500 ms starts the flow.
        // ---- v4.2.0: the repair MACRO key --------------------------------
        // A real press of the macro key (the player's own; in v4.2.2 the
        // flow itself never presses it) sends the configured command
        // exactly like a chat Enter would (GuiScreen.sendChatMessage
        // mirror). Vanilla gating makes this in-game only: runTick never
        // ticks the keybind while a screen is up. The drain runs every
        // tick INCLUDING while a flow runs - the macro key is YOUR manual
        // repair key now.
        boolean macroSent = RepairMacro.consumeAndSend(mc, player,
                brain.getSettings().command);
        thisTickMacroPressed = macroSent;
        if (macroSent) {
            // v4.5.0: every manual repair key press is an event worth the file
            DebugLog.log("macro", "repair key press -> " + brain.getSettings().command
                    + " sent (chat-Enter mirror); flow=" + brain.stateName()
                    + (brain.getSettings().mode == RepairBrain.MODE_MANUAL
                        ? " (the watch records this press for the profile)" : ""));
        }

        if (RepairKeybind.consumePress()) {
            triggerRepair(mc, player, false);
        } else if (RepairKeybind.takeHint()) {
            // the hint is only drawn when a flow could actually start;
            // while busy/cooling down it is swallowed silently
            if (!brain.isBusy() && brain.getCooldownRemaining() == 0) {
                chatOnClient(mc, "info", "Press " + RepairKeybind.name()
                        + " again to repair");
            }
        }

        // apply a finished native (exe) flow result on the client thread
        RepairBrain.NativeResult nativeResult = pendingNativeResult;
        if (nativeResult != null) {
            pendingNativeResult = null;
            activeFlow.set(null);
        }
        // ... and a finished exe bottle drop
        RepairBrain.NativeResult dropResult = pendingDropResult;
        if (dropResult != null) {
            pendingDropResult = null;
            activeDrop.set(null);
        }

        RepairBrain.Snapshot snapshot = buildSnapshot(mc, player);
        OutputAdapter adapter = new OutputAdapter(mc, player);
        if (dropResult != null) {
            brain.applyNativeDropResult(dropResult, snapshot, adapter);
        }
        if (nativeResult != null) {
            brain.applyNativeResult(nativeResult, snapshot, adapter);
        }
        brain.tick(snapshot, adapter);

        // ---- v4.5.0: the debug-log telemetry ------------------------------
        logScreenTransitions(mc);
        logDamageTelemetry(mc, player, snapshot);
        watchdogLeftOpenScreen(mc);
        // persist the profile whenever it learned something
        if (profile.isDirty()) {
            profile.clearDirty();
            ArmorRepairConfig.saveManualProfile(profile);
        }
    }

    /** v4.5.0: every screen open/close transition lands in the debug log. */
    private void logScreenTransitions(Minecraft mc) {
        net.minecraft.client.gui.GuiScreen cur = mc.currentScreen;
        if (cur != lastScreen) {
            DebugLog.log("gui", "screen "
                    + (lastScreen == null ? "(in game)" : lastScreen.getClass().getSimpleName())
                    + " -> " + (cur == null ? "(in game)" : cur.getClass().getSimpleName())
                    + "; flow=" + brain.stateName());
            // a flow-owned screen that vanished on its own (the player closed
            // it, a world change swallowed it) releases the ownership marker
            if (screenOpenByFlow && !(cur instanceof net.minecraft.client.gui.inventory.GuiInventory)) {
                screenOpenByFlow = false;
            }
            lastScreen = cur;
        }
    }

    /**
     * v4.5.0: the damage-taken markers - the exact correlation the debug
     * file exists to prove ("taking damage and inventory is opened and just
     * few ticks before the repair swap happened > inventory close failure").
     * One line per fresh hurt, plus a PVP-EDGE line when it happened with
     * the inventory open near the flow's swap phases.
     */
    private void logDamageTelemetry(Minecraft mc, EntityPlayerSP player,
                                    RepairBrain.Snapshot snapshot) {
        if (player.hurtTime > 0 && lastHurtTime <= 0) {
            boolean invOpen = mc.currentScreen instanceof net.minecraft.client.gui.inventory.GuiInventory;
            DebugLog.log("combat", "DAMAGE taken (hurtTime " + player.hurtTime
                    + "); invScreenOpen=" + invOpen + "; flow=" + brain.stateName()
                    + "; held=" + player.inventory.currentItem);
            if (invOpen) {
                DebugLog.log("combat", "PVP-EDGE: damage with the inventory open - "
                        + (brain.isBusy()
                            ? "a flow is running (" + brain.stateName() + "): a dropped "
                                + "wear-back click here is exactly the close-failure chain"
                            : "no flow running, but window clicks may be rejected until "
                                + "the screen is closed"));
            }
        }
        lastHurtTime = player.hurtTime;
    }

    /**
     * v4.5.0: the inventory-left-open watchdog. When the FLOW owns the open
     * inventory screen but no flow has been running for over a second, the
     * screen is closed the vanilla way (C0D + screen down) and the event is
     * logged - the "inventory left open for longer" report can no longer
     * survive unnoticed.
     */
    private void watchdogLeftOpenScreen(Minecraft mc) {
        if (!screenOpenByFlow) return;
        boolean invOpen = mc.currentScreen instanceof net.minecraft.client.gui.inventory.GuiInventory;
        if (!invOpen) {
            screenOpenByFlow = false; // gone on its own (already handled above)
            return;
        }
        if (!brain.isBusy()
                && mc.thePlayer != null
                && clientTicks - screenOpenByFlowAtTick > 20) {
            log("warn", "the flow left the inventory screen open - closing it "
                    + "(this was INVENTORY_LEFT_OPEN, now self-healed)");
            closeFlowScreen(mc);
        }
    }

    /** The vanilla E/Esc close path for the flow-owned inventory screen. */
    private void closeFlowScreen(Minecraft mc) {
        EntityPlayerSP p = mc.thePlayer;
        if (p != null && mc.currentScreen instanceof net.minecraft.client.gui.inventory.GuiInventory) {
            DebugLog.log("gui", "closing the flow-owned inventory screen (C0D "
                    + "CloseWindow(0), exactly like the player pressing E)");
            p.closeScreen();
        }
        screenOpenByFlow = false;
    }

    /**
     * Capture chat lines for the brain AND the native flow. Total logging of
     * every server line goes to the console (debugChat).
     */
    @SubscribeEvent
    public void onChatReceived(ClientChatReceivedEvent event) {
        if (event.type != 0 && event.type != 1) return; // chat + system messages only
        net.minecraft.util.IChatComponent msg = event.message;
        if (msg == null) return;
        String text = msg.getUnformattedText();
        if (text == null) return;
        text = text.trim();
        if (text.isEmpty()) return;
        // v4.5.0: EVERY server line lands in the debug file (the context for
        // every decision); the console mirror stays behind debugChat
        DebugLog.log("chat", "<- \"" + text + "\"");
        if (ArmorRepairConfig.debugChat) {
            ArmorRepair.LOGGER.info("[chat] type=" + event.type + " \"" + text + "\"");
        }
        // The chat event may fire on a network thread depending on the channel
        // setup, so the shared list is guarded.
        synchronized (pendingReplies) {
            if (pendingReplies.size() < 8) {
                pendingReplies.add(text);
            }
        }
        if (NativeFlow.REPLY_QUEUE.size() < 16) {
            NativeFlow.REPLY_QUEUE.add(text);
        }
    }

    /**
     * v4.1.0: the helper EXE opens the flow's screens with REAL key presses
     * (the vanilla runTick E/T path runs unmodified - the mod never calls
     * displayGuiScreen for a flow anymore, it only coordinates). This event
     * swaps the about-to-open vanilla screen for its guarded twin WHILE A
     * FLOW IS ACTIVE, which keeps the click/key guard working: the screen
     * the exe just opened is click-dead for the player, and only the keys
     * the flow announces pass through. Screens opened when no flow runs are
     * never touched.
     */
    @SubscribeEvent
    public void onGuiOpen(GuiOpenEvent event) {
        if (event == null || event.gui == null) return;
        DebugLog.log("gui", "GuiOpenEvent: " + event.gui.getClass().getSimpleName()
                + " (flow=" + brain.stateName() + ")");
        // v4.4.6: the flow input lock first (packet-mode click phases) - the
        // flow's screens become the fully-locked twin (all keys dead, all
        // clicks dead, ONLY Esc bails) and chat opens are canceled.
        if (FlowLockHost.onGuiOpen(event)) return;
        if (!ArmorRepairConfig.guardInput || !InputGuard.isActive()) {
            // v4.5.0 exe-mode screen ownership: the helper exe pressed E for
            // the flow - the inventory screen it opens is FLOW-OWNED, so the
            // terminal paths and the watchdog may close it
            if (event.gui instanceof net.minecraft.client.gui.inventory.GuiInventory
                    && brain.isBusy()) {
                screenOpenByFlow = true;
                screenOpenByFlowAtTick = clientTicks;
            }
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.thePlayer == null) return;
        // v4.2.0: the flow opens only the inventory (the macro key press
        // sends the command with no screen up) - only the inventory twin
        // is ever swapped in.
        if (event.gui instanceof GuiInventory
                && !(event.gui instanceof GuardedScreens.ArmorRepairScreen)) {
            event.gui = new GuardedScreens.GuardedInventory(mc.thePlayer);
        }
    }

    /**
     * v4.4.6: while the flow input lock holds the player, every in-game
     * mouse event is canceled - Forge 1.8.9 posts MouseEvent before the
     * vanilla processing and skips ALL of it (setKeyBindState, onTick -
     * attack/use/pick never fire) when the event is canceled.
     * Bytecode-verified against the shipped forgeBin.
     */
    @SubscribeEvent
    public void onMouseInput(MouseEvent event) {
        if (event == null) return;
        if (FlowInputLock.shouldCancelMouse()
                && Minecraft.getMinecraft().currentScreen == null) {
            event.setCanceled(true);
        }
    }

    private RepairBrain.Snapshot buildSnapshot(Minecraft mc, EntityPlayerSP player) {
        RepairBrain.ItemView[] hotbar = new RepairBrain.ItemView[9];
        RepairBrain.ItemView[] main = new RepairBrain.ItemView[27];
        RepairBrain.ItemView[] armor = new RepairBrain.ItemView[4];

        for (int i = 0; i < 9; i++) {
            hotbar[i] = view(player.inventory.mainInventory[i]);
        }
        for (int i = 0; i < 27; i++) {
            main[i] = view(player.inventory.mainInventory[9 + i]);
        }
        for (int i = 0; i < 4; i++) {
            // Read through the container so the data source is exactly the
            // slots the brain clicks: container slot 8 - i == armorInventory[i]
            // (slot 5 helmet .. slot 8 boots).
            armor[i] = view(player.inventoryContainer.getSlot(8 - i).getStack());
        }

        boolean playerActive = !player.isDead && !player.isSpectator();
        // Window 0 is only clickable when it is the OPEN container (no chest or
        // other GUI container) and the current screen does not swallow input.
        // Our own inventory screen is fine - that is the vanilla click surface.
        boolean canClick = player.openContainer == player.inventoryContainer
                && screenAllowsClicks(mc.currentScreen);

        String[] replies;
        synchronized (pendingReplies) {
            replies = pendingReplies.isEmpty()
                    ? new String[0]
                    : pendingReplies.toArray(new String[pendingReplies.size()]);
            pendingReplies.clear();
        }

        boolean invScreenOpen = mc.currentScreen instanceof GuiInventory;

        // ---- v3.0.0 extras ------------------------------------------------
        boolean screenClear = mc.currentScreen == null;
        boolean nativeAvailable = ArmorRepairConfig.exeMode() && HelperBridge.isWindows();
        boolean[] keyUsable = new boolean[9];
        for (int i = 0; i < 9; i++) {
            keyUsable[i] = WinKeys.isUsable(
                    mc.gameSettings.keyBindsHotbar[i].getKeyCode());
        }
        int healPotionSlot = scanHealPotionSlot(player);

        // ---- v4.3.0: empty bottle + combat-calm reads ----------------------
        int bottleSlot = scanBottleSlot(player);
        // combat = attacking, using an item (potions, eating, blocking) or
        // taking damage - any of these within the last ticks keeps the
        // bottle drop off (it swaps the held item and must not fight the
        // player's spam clicking for the hand)
        if (mc.gameSettings.keyBindAttack.isKeyDown()
                || mc.gameSettings.keyBindUseItem.isKeyDown()
                || player.hurtTime > 0) {
            lastCombatTick = clientTicks;
        }
        int ticksSinceCombat = lastCombatTick == Long.MIN_VALUE
                ? Integer.MAX_VALUE : (int) (clientTicks - lastCombatTick);

        return new RepairBrain.Snapshot(playerActive, canClick, invScreenOpen,
                player.inventory.currentItem, hotbar, main, armor, replies,
                screenClear, nativeAvailable, keyUsable, healPotionSlot,
                bottleSlot, ticksSinceCombat, thisTickMacroPressed);
    }

    /** First hotbar slot holding an EMPTY glass bottle (-1 = none). Only the
     *  bare bottle item counts - a water bottle is a potion item and is
     *  never dropped by the mod. */
    private static int scanBottleSlot(EntityPlayerSP player) {
        try {
            for (int i = 0; i < 9; i++) {
                ItemStack s = player.inventory.mainInventory[i];
                if (s == null) continue;
                if (s.getItem() == net.minecraft.init.Items.glass_bottle) return i;
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    /** First hotbar slot with a splash potion of healing (-1 = none). */
    private static int scanHealPotionSlot(EntityPlayerSP player) {
        try {
            for (int i = 0; i < 9; i++) {
                ItemStack s = player.inventory.mainInventory[i];
                if (s == null || !(s.getItem() instanceof ItemPotion)) continue;
                ItemPotion potion = (ItemPotion) s.getItem();
                if (!potion.isSplash(s.getMetadata())) continue;
                for (Object o : potion.getEffects(s)) {
                    net.minecraft.potion.PotionEffect e =
                            (net.minecraft.potion.PotionEffect) o;
                    if (e.getPotionID() == net.minecraft.potion.Potion.heal.id) return i;
                }
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static boolean screenAllowsClicks(GuiScreen screen) {
        // null (in game), the own inventory screen and the chat box: in all
        // three the player container is the open container and clicking it is
        // indistinguishable from a player action. Any other screen (chest,
        // crafting table, book, ...) either has another open container (caught
        // by the canClick container check) or swallows keyboard input.
        return screen == null
                || screen instanceof GuiInventory
                || screen instanceof net.minecraft.client.gui.GuiChat;
    }

    private static RepairBrain.ItemView view(ItemStack stack) {
        if (stack == null) return new RepairBrain.ItemView(-1, 0, 0, 0);
        return new RepairBrain.ItemView(
                Item.getIdFromItem(stack.getItem()),
                stack.stackSize,
                stack.getItemDamage(),
                stack.getMaxDamage());
    }

    // ------------------------------------------------------------ native flow

    private void cancelNativeFlow() {
        NativeFlow flow = activeFlow.getAndSet(null);
        if (flow != null) flow.cancel();
    }

    private void cancelDiagnoseFlow() {
        DiagnoseFlow flow = activeDiagnose.getAndSet(null);
        if (flow != null) flow.cancel();
    }

    private void cancelDropFlow() {
        BottleDropFlow flow = activeDrop.getAndSet(null);
        if (flow != null) flow.cancel();
    }

    static void log(String level, String message) {
        // v4.5.0: the FULL narrative always lands in the debug log file -
        // this is the funnel every brain/flow line flows through
        DebugLog.log(level, "flow", message);
        if ("warn".equals(level)) {
            ArmorRepair.LOGGER.warn(message);
        } else if ("error".equals(level)) {
            ArmorRepair.LOGGER.error(message);
        } else if ("debug".equals(level)) {
            ArmorRepair.LOGGER.debug(message);
        } else {
            ArmorRepair.LOGGER.info(message);
        }
    }

    /** True when running on the Minecraft client thread. */
    private static boolean isClientThread() {
        return "Client thread".equals(Thread.currentThread().getName());
    }

    /** Sends a minimal colored chat line on the client thread. */
    static void chatOnClient(final Minecraft mc, final String kind, final String message) {
        final String color = "success".equals(kind) ? EnumChatFormatting.GREEN.toString()
                : "fail".equals(kind) ? EnumChatFormatting.RED.toString()
                : "info".equals(kind) ? EnumChatFormatting.GRAY.toString()
                : EnumChatFormatting.YELLOW.toString();
        Runnable send = new Runnable() {
            public void run() {
                if (mc.thePlayer != null) {
                    mc.thePlayer.addChatMessage(new ChatComponentText(
                            color + "[AR] " + EnumChatFormatting.WHITE + message));
                }
            }
        };
        if (isClientThread()) {
            send.run();
        } else {
            mc.addScheduledTask(send);
        }
    }

    private final class OutputAdapter implements RepairBrain.Output {
        private final Minecraft mc;
        private final EntityPlayerSP player;

        OutputAdapter(Minecraft mc, EntityPlayerSP player) {
            this.mc = mc;
            this.player = player;
        }

        @Override
        public boolean startNativeFlow(final int armorIndex, final int hotbarE,
                                       RepairBrain.Snapshot snapshotAtStart) {
            if (!HelperBridge.isWindows()) return false;
            if (activeFlow.get() != null) return false;
            final RepairBrain.ItemView armorView =
                    snapshotAtStart.armor[3 - armorIndex];
            final int originalHeld = snapshotAtStart.selectedHotbar;
            NativeFlow flow = new NativeFlow(brain, armorIndex, hotbarE,
                    originalHeld, armorView, new NativeFlow.Listener() {
                        public void onNativeFinished(RepairBrain.NativeResult result) {
                            pendingNativeResult = result;
                        }
                    });
            if (!activeFlow.compareAndSet(null, flow)) return false;
            NativeFlow.REPLY_QUEUE.clear();
            nativeExecutor.execute(flow);
            return true;
        }

        @Override
        public void cancelNativeFlow() {
            ArmorRepairHandler.this.cancelNativeFlow();
        }

        @Override
        public boolean startNativeDrop(int bottleSlot, RepairBrain.ItemView bottleView,
                                       int originalHeld, boolean wholeStack,
                                       RepairBrain.Snapshot snapshotAtStart) {
            if (!HelperBridge.isWindows()) return false;
            if (activeDrop.get() != null || activeFlow.get() != null) return false;
            BottleDropFlow flow = new BottleDropFlow(bottleSlot, bottleView, originalHeld,
                    wholeStack,
                    new BottleDropFlow.Listener() {
                        public void onDropFinished(RepairBrain.NativeResult result) {
                            pendingDropResult = result;
                        }
                    });
            if (!activeDrop.compareAndSet(null, flow)) return false;
            nativeExecutor.execute(flow);
            return true;
        }

        @Override
        public void cancelNativeDrop() {
            ArmorRepairHandler.this.cancelDropFlow();
        }

        @Override
        public void dropHeldItem(boolean dropAll) {
            // EXACTLY the vanilla runTick Q path: EntityPlayerSP.dropOneItem
            // sends C07PacketPlayerDigging(DROP_ITEM) for one item or
            // (v4.4.3 whole-stack) C07PacketPlayerDigging(DROP_ALL_ITEMS) for
            // the entire held stack - the same packet and the same drop the
            // real Q press (Q vs Ctrl+Q) produces.
            player.dropOneItem(dropAll);
            DebugLog.log("drop", "C07PacketPlayerDigging("
                    + (dropAll ? "DROP_ALL_ITEMS" : "DROP_ITEM") + ") - "
                    + (dropAll ? "the whole held stack" : "one item") + " dropped");
            if (ArmorRepairConfig.debug) {
                ArmorRepair.LOGGER.info("[drop] C07PacketPlayerDigging("
                        + (dropAll ? "DROP_ALL_ITEMS" : "DROP_ITEM") + ") - "
                        + (dropAll ? "the whole held stack" : "one item")
                        + " dropped");
            }
        }

        @Override
        public void chatLine(String kind, String message) {
            if (!ArmorRepairConfig.chatNotifications) return;
            chatOnClient(mc, kind, message);
        }

        @Override
        public void clickSwap(int containerSlot, int hotbarIndex) {
            // window 0 = player inventory container, mode 2 = swap with the
            // hotbar slot given as the button. This is EXACTLY the call the
            // vanilla inventory screen makes for the 1..9 keys, including the
            // local prediction and the transaction id.
            ItemStack prediction = mc.playerController.windowClick(
                    0, containerSlot, hotbarIndex, 2, player);
            // v4.5.0: every click lands in the debug file, always
            DebugLog.log("click", "C0EPacketClickWindow(window=0, slot=" + containerSlot
                    + ", button=" + hotbarIndex + ", mode=2 SWAP) -> prediction: "
                    + (prediction == null ? "null (normal for mode 2)" : prediction.toString()));
            if (ArmorRepairConfig.debug) {
                ArmorRepair.LOGGER.info("[click] C0EPacketClickWindow(window=0, slot="
                        + containerSlot + ", button=" + hotbarIndex + ", mode=2 SWAP) -> "
                        + "local prediction: " + (prediction == null
                                ? "null (normal for mode 2)" : prediction.toString()));
            }
        }

        @Override
        public void setHeld(int hotbarIndex) {
            // Identical to the vanilla PlayerControllerMP.syncCurrentPlayItem
            // path: select the slot locally and tell the server with C09.
            player.inventory.currentItem = hotbarIndex;
            player.sendQueue.addToSendQueue(new C09PacketHeldItemChange(hotbarIndex));
            DebugLog.log("held", "C09PacketHeldItemChange(" + hotbarIndex
                    + ") - now holding hotbar slot " + hotbarIndex);
            if (ArmorRepairConfig.debug) {
                ArmorRepair.LOGGER.info("[held] C09PacketHeldItemChange(" + hotbarIndex
                        + ") - now holding hotbar slot " + hotbarIndex);
            }
        }

        @Override
        public void sendChat(String message) {
            DebugLog.log("send", "C01PacketChatMessage \"" + message + "\"");
            if (ArmorRepairConfig.debug) {
                ArmorRepair.LOGGER.info("[chat->] C01PacketChatMessage \"" + message + "\"");
            }
            player.sendChatMessage(message);
        }

        @Override
        public void openInventory() {
            // EXACTLY the vanilla Minecraft.runTick E-key path: the C16 status
            // packet goes out first, then the screen opens. SkyPVP-style cores
            // gate window clicks on this.
            if (!(mc.currentScreen instanceof GuiInventory)) {
                player.sendQueue.addToSendQueue(new C16PacketClientStatus(
                        C16PacketClientStatus.EnumState.OPEN_INVENTORY_ACHIEVEMENT));
                mc.displayGuiScreen(new GuiInventory(player));
            }
            // v4.5.0: the flow owns this screen until it closes it again
            screenOpenByFlow = true;
            screenOpenByFlowAtTick = clientTicks;
            DebugLog.log("gui", "C16 OPEN_INVENTORY_ACHIEVEMENT + GuiInventory - the "
                    + "inventory screen is open like pressing E (FLOW-OWNED)");
            if (ArmorRepairConfig.debug) {
                ArmorRepair.LOGGER.info("[gui] C16 OPEN_INVENTORY_ACHIEVEMENT + GuiInventory "
                        + "- the inventory screen is open like pressing E");
            }
        }

        @Override
        public void closeInventory() {
            // EXACTLY the vanilla GuiContainer.keyTyped(E/Esc) path:
            // EntityPlayerSP.closeScreen() sends C0D CloseWindow(0), runs
            // onContainerClosed and drops the screen. Only ever closes the
            // player's OWN inventory screen, nothing else.
            if (mc.currentScreen instanceof GuiInventory) {
                player.closeScreen();
                DebugLog.log("gui", "C0D CloseWindow(0) - the inventory screen is "
                        + "closed like pressing E");
                if (ArmorRepairConfig.debug) {
                    ArmorRepair.LOGGER.info("[gui] C0D CloseWindow(0) - the inventory screen "
                            + "is closed like pressing E");
                }
            }
            screenOpenByFlow = false;
        }

        /**
         * v4.5.0: the terminal-path guarantee - a screen the FLOW opened is
         * closed here no matter which ending the flow took. Only the
         * flow-owned screen is touched; a screen the player opened
         * themselves is never closed.
         */
        @Override
        public void ensureInventoryClosed(String reason) {
            if (!screenOpenByFlow) return; // nothing the flow opened
            if (mc.currentScreen instanceof GuiInventory) {
                DebugLog.log("gui", "INVENTORY_LEFT_OPEN at flow end (" + reason
                        + ") - closing it now");
                log("warn", "the flow ended but its inventory screen was still open ("
                        + reason + ") - closed automatically");
                player.closeScreen();
            }
            screenOpenByFlow = false;
        }

        @Override
        public void log(String level, String message) {
            ArmorRepairHandler.log(level, message);
            if (ArmorRepairConfig.echoToChat && player != null
                    && ("warn".equals(level) || "error".equals(level) || "info".equals(level))) {
                chatOnClient(mc, "error".equals(level) ? "fail" : "warn", message);
            }
        }

        @Override
        public void testLine(String kind, String message) {
            // The /armorrepair test report ALWAYS goes to the chat - it is the
            // direct answer to the command - and always into the log file.
            final String color = "pass".equals(kind) ? EnumChatFormatting.GREEN.toString()
                    : "fail".equals(kind) ? EnumChatFormatting.RED.toString()
                    : EnumChatFormatting.AQUA.toString();
            final String text = message;
            Runnable send = new Runnable() {
                public void run() {
                    if (player != null) {
                        player.addChatMessage(new ChatComponentText(
                                color + "[AR-TEST] " + EnumChatFormatting.WHITE + text));
                    }
                }
            };
            if (isClientThread()) {
                send.run();
            } else {
                mc.addScheduledTask(send);
            }
            ArmorRepairHandler.log("info", "[test/" + kind + "] " + message);
        }
    }
}
