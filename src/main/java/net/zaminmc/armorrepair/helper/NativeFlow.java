package net.zaminmc.armorrepair.helper;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemPotion;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.zaminmc.armorrepair.ArmorRepair;
import net.zaminmc.armorrepair.RepairBrain;
import net.minecraftforge.fml.relauncher.ReflectionHelper;

/**
 * v3.0.0 EXE-mode repair flow. Runs on the background "ArmorRepair-Native"
 * executor while the {@link RepairBrain} waits in its NATIVE state.
 *
 * Every game-visible action is a REAL input event posted into the Minecraft
 * window by the external ArmorRepairHelper exe (PostMessage):
 *
 *   1. E key        -> vanilla runTick sends C16 OPEN_INVENTORY + GuiInventory
 *   2. mouse hover  -> WM_MOUSEMOVE over the armor slot (cursor never moves)
 *   3. digit key    -> vanilla GuiContainer.checkHotbarKeys sends the mode-2
 *                      number-key swap packet with a valid transaction id
 *   4. E key        -> vanilla GuiInventory closes + C0D CloseWindow
 *   5. digit key    -> vanilla hotbar select + C09 HeldItemChange
 *   6. T key        -> vanilla opens GuiChat
 *   7. WM_CHAR text -> vanilla GuiChat types the repair command
 *   8. Enter        -> vanilla sends C01 ChatMessage
 *   9. repair confirmed by the server's chat reply or durability sync
 *  10. E, hover, digit, E -> the piece is swapped back onto the armor slot
 *  11. final digit  -> selects the splash potion of healing (if one is in the
 *                      hotbar) or the previously held slot
 *
 * The mod itself never touches a packet in this mode - it only READS state
 * (screens, inventory, the hovered slot) to verify each step, exactly like a
 * human watching the screen. Speed comes from state-aware polling (5 ms)
 * instead of fixed tick delays: the whole armor-off window is typically a few
 * hundred milliseconds.
 */
public final class NativeFlow implements Runnable {

    /** Chat lines the handler captured; polled for the repair confirmation. */
    public static final ConcurrentLinkedQueue<String> REPLY_QUEUE = new ConcurrentLinkedQueue<String>();

    /** GuiContainer.theSlot (hovered slot) - SRG name first, then MCP name. */
    private static Field theSlotField;
    private static boolean theSlotTried;

    /** GUI-space y position of the armor slots in GuiInventory (x is always 8). */
    private static final int[] ARMOR_SLOT_Y = {8, 26, 44, 62}; // helmet..boots

    private static final long SCREEN_WAIT_MS = 900;
    private static final long ACTION_WAIT_MS = 450;
    private static final long HOVER_WAIT_MS = 500;
    private static final long HOVER_FALLBACK_SLEEP_MS = 90;
    private static final long POLL_MS = 5;
    private static final long ROLLBACK_SCREEN_WAIT_MS = 3000;

    public interface Listener {
        /** Called exactly once when the flow ends (executor thread). */
        void onNativeFinished(RepairBrain.NativeResult result);
    }

    private final RepairBrain brain;
    private final RepairBrain.Settings cfg;
    private final int armorIndex;      // 0=helmet..3=boots
    private final int hotbarE;         // empty hotbar slot used as the staging slot
    private final int originalHeld;    // hotbar index the player had selected
    private final Item armorItem;
    private final Listener listener;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    private final long startedAt = System.nanoTime();
    private boolean armorMoved;
    private boolean openedScreenByUs;
    private String failReason;
    private String lastReply;
    private boolean permissionDenied;
    private boolean sawDurabilityDrop;

    public NativeFlow(RepairBrain brain, int armorIndex, int hotbarE, int originalHeld,
                      RepairBrain.ItemView armorView, Listener listener) {
        this.brain = brain;
        this.cfg = brain.getSettings();
        this.armorIndex = armorIndex;
        this.hotbarE = hotbarE;
        this.originalHeld = originalHeld;
        this.armorItem = armorView != null && armorView.isPresent()
                ? Item.getItemById(armorView.id) : null;
        this.listener = listener;
    }

    public void cancel() {
        cancelled.set(true);
    }

    // ------------------------------------------------------------------ run

    @Override
    public void run() {
        RepairBrain.NativeResult result;
        try {
            result = execute();
        } catch (Abort a) {
            result = rollback(a);
        } catch (HelperBridge.HelperException he) {
            log("warn", "helper died mid-flow: " + he.getMessage() + " - restarting it for the rollback");
            String err = HelperBridge.ensureAlive();
            if (err != null) {
                result = catastrophic("helper exe is unavailable (" + err + ") and the "
                        + pieceName() + " is still off - re-equip it manually");
            } else {
                result = rollback(new Abort("helper died: " + he.getMessage()));
            }
        } catch (Throwable t) {
            log("error", "native flow crashed: " + t);
            result = rollback(new Abort("internal error: " + t));
        }
        if (listener != null) listener.onNativeFinished(result);
    }

    private RepairBrain.NativeResult execute() throws Abort, HelperBridge.HelperException {
        Minecraft mc = Minecraft.getMinecraft();

        // ---- prepare ------------------------------------------------------
        requirePlayer(mc);
        String err = HelperBridge.ensureAlive();
        if (err != null) throw new Abort("helper unavailable: " + err);

        // keybinds must be keyboard keys the exe can post
        int invVk = keyOrNull(mc, "keyBindInventory");
        int chatVk = keyOrNull(mc, "keyBindChat");
        int hotVk = hotbarKey(hotbarE);
        if (hotVk < 0) throw new Abort("hotbar slot " + (hotbarE + 1)
                + " is bound to a mouse button - cannot select it with the helper");

        int beforeDamage = currentDamage(mc);

        // geometry: MC window client rect + GUI scale -> armor slot center
        int[] rect = HelperBridge.winRect();
        if (rect[4] == 1) throw new Abort("the Minecraft window is minimized - deferring");
        final ScaledResolution sr = onClientThread(mc, new Callable<ScaledResolution>() {
            public ScaledResolution call() {
                return new ScaledResolution(Minecraft.getMinecraft());
            }
        }, null);
        if (sr == null) throw new Abort("could not read the GUI scale");
        int guiLeft = (sr.getScaledWidth() - 176) / 2;
        int guiTop = (sr.getScaledHeight() - 166) / 2;
        float px = rect[2] / (float) sr.getScaledWidth();
        float py = rect[3] / (float) sr.getScaledHeight();
        final int hoverX = rect[0] + Math.round((guiLeft + 8 + 8) * px);
        final int hoverY = rect[1] + Math.round((guiTop + ARMOR_SLOT_Y[armorIndex] + 8) * py);

        // wait until the player has no screen open (they may just have closed chat)
        waitFor("no screen open", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen == null;
            }
        });

        log("info", "EXE flow: " + pieceName() + " -> hotbar " + hotbarE + " (hover target "
                + hoverX + "," + hoverY + ", window " + rect[2] + "x" + rect[3] + ")");

        // ---- phase A: armor -> hotbar (E, hover armor slot, digit) --------
        openInventory(mc, invVk);
        waitFor("inventory screen", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen instanceof GuiInventory;
            }
        });
        hoverArmorSlot(hoverX, hoverY);
        tapKey(hotVk, "hotbar digit " + (hotbarE + 1));
        waitFor("armor in hotbar " + hotbarE, ACTION_WAIT_MS, new Condition() {
            public boolean holds() {
                return armorInStage(mc()) && !armorSlotOccupied(mc());
            }
        });
        armorMoved = true;
        closeInventory(mc, invVk);
        waitFor("inventory closed", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen == null;
            }
        });

        // ---- phase B: select the piece, open chat, type, send -------------
        if (heldNow(mc) != hotbarE) {
            tapKey(hotVk, "select hotbar " + hotbarE);
            waitFor("armor held", ACTION_WAIT_MS, new Condition() {
                public boolean holds() {
                    return heldNow(mc()) == hotbarE;
                }
            });
        }
        openChat(mc, chatVk);
        waitFor("chat screen", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen instanceof GuiChat;
            }
        });
        HelperBridge.type(cfg.command);
        HelperBridge.pressEnter();
        long enterAt = System.currentTimeMillis();
        // soft wait first, then one Enter retry before the hard wait aborts
        long softDeadline = System.currentTimeMillis() + 400;
        while (mc.currentScreen != null && System.currentTimeMillis() < softDeadline) {
            checkCancelled();
            requirePlayer(mc);
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                throw new Abort("interrupted waiting for the chat to close");
            }
        }
        if (mc.currentScreen instanceof GuiChat) {
            log("debug", "the first Enter did not close the chat - sending it again");
            HelperBridge.pressEnter();
        }
        waitFor("chat closed", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen == null;
            }
        });
        log("debug", "command sent (" + (System.currentTimeMillis() - enterAt)
                + "ms): " + cfg.command);

        // ---- phase C: wait for the server to confirm the repair -----------
        long timeoutMs = Math.max(20, cfg.repairTimeoutTicks) * 50L;
        while (true) {
            checkCancelled();
            requirePlayer(mc);
            pollReplies();
            if (failReason != null) throw new Abort(failReason);
            if (repairConfirmed(mc, beforeDamage)) break;
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                throw new Abort("interrupted while waiting for the server reply");
            }
            if (System.currentTimeMillis() - enterAt > timeoutMs) {
                throw new Abort("no server reply within " + cfg.repairTimeoutTicks
                        + " ticks - no permission? command disabled? lag?");
            }
        }
        int afterDamage = currentDamage(mc);
        if (afterDamage < beforeDamage) sawDurabilityDrop = true;

        // ---- phase D: armor back onto the body ----------------------------
        swapBack(mc, invVk, hotVk, hoverX, hoverY);

        // ---- phase E: select the splash healing potion (or previous slot) -
        int target = finalSlot(mc);
        String targetNote;
        if (target >= 0 && heldNow(mc) != target) {
            int vk = hotbarKey(target);
            if (vk >= 0) {
                tapKey(vk, "final slot select");
                final int t = target;
                waitFor("final slot " + t + " selected", ACTION_WAIT_MS, new Condition() {
                    public boolean holds() {
                        return heldNow(mc()) == t;
                    }
                });
                targetNote = target == originalHeld
                        ? "previous slot restored" : "splash healing potion selected (slot "
                        + (target + 1) + ")";
            } else {
                targetNote = "final slot " + (target + 1) + " is mouse-bound - keeping the "
                        + "current selection";
            }
        } else {
            targetNote = target == heldNow(mc) ? "selection unchanged" : "previous slot restored";
        }

        String note = pieceName() + " repaired in " + elapsedMs() + " ms; " + targetNote
                + (sawDurabilityDrop ? "; durability synced" : "; confirmed by the server reply");
        log("info", "EXE flow DONE: " + note);
        return result(true, false, null, note);
    }

    /** Phase D as a method so the rollback reuses the exact same clicks. */
    private void swapBack(Minecraft mc, int invVk, int hotVk, int hoverX, int hoverY)
            throws Abort, HelperBridge.HelperException {
        openInventory(mc, invVk);
        waitFor("inventory screen (restore)", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen instanceof GuiInventory;
            }
        });
        hoverArmorSlot(hoverX, hoverY);
        tapKey(hotVk, "hotbar digit " + (hotbarE + 1) + " (restore)");
        waitFor("armor back in its slot", ACTION_WAIT_MS, new Condition() {
            public boolean holds() {
                return armorSlotOccupied(mc()) && !armorInStage(mc());
            }
        });
        armorMoved = false;
        closeInventory(mc, invVk);
        waitFor("inventory closed (restore)", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen == null;
            }
        });
    }

    // -------------------------------------------------------------- rollback

    private RepairBrain.NativeResult rollback(Abort a) {
        Minecraft mc = Minecraft.getMinecraft();
        try {
            boolean playerOk = mc.thePlayer != null && !mc.thePlayer.isDead;
            if (!playerOk) {
                return catastrophic("the flow aborted (" + a.getMessage()
                        + ") and the player is dead/switched - check your hotbar slot "
                        + (hotbarE + 1) + " for the " + pieceName());
            }
            if (!armorMoved && !armorInStage(mc) && armorSlotOccupied(mc)) {
                // nothing (or only the server) moved the piece: just close our screen
                if (openedScreenByUs && mc.currentScreen instanceof GuiInventory) {
                    try {
                        closeInventory(mc, keyOrNull(mc, "keyBindInventory"));
                    } catch (Throwable ignored) {
                    }
                }
                log("warn", "EXE flow failed before the swap (" + a.getMessage() + ") - nothing to undo");
                return result(false, permissionDenied, a.getMessage(), "nothing was moved");
            }
            if (!armorInStage(mc)) {
                return catastrophic(a.getMessage() + " - and the " + pieceName()
                        + " is neither equipped nor in hotbar slot " + (hotbarE + 1)
                        + "; check your inventory");
            }

            // give the player a moment to close whatever GUI they opened
            long deadline = System.currentTimeMillis() + ROLLBACK_SCREEN_WAIT_MS;
            while (mc.currentScreen != null
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(50);
                checkCancelled();
            }
            if (mc.currentScreen != null) {
                return catastrophic(a.getMessage() + " - a GUI stayed open, so the rollback "
                        + "could not run; press E and move the " + pieceName()
                        + " from hotbar slot " + (hotbarE + 1) + " back onto your body");
            }

            String err = HelperBridge.ensureAlive();
            if (err != null) {
                return catastrophic("helper exe unavailable for the rollback (" + err
                        + "); press E and move the " + pieceName() + " from hotbar slot "
                        + (hotbarE + 1) + " back onto your body");
            }
            int invVk = keyOrNull(mc, "keyBindInventory");
            int hotVk = hotbarKey(hotbarE);
            swapBack(mc, invVk, hotVk,
                    lastHoverX, lastHoverY);
            // restore the previously held slot
            if (originalHeld >= 0 && originalHeld != hotbarE && heldNow(mc) != originalHeld) {
                int vk = hotbarKey(originalHeld);
                if (vk >= 0) HelperBridge.key(vk);
            }
            log("warn", "EXE flow rolled back (" + a.getMessage() + ") - " + pieceName()
                    + " re-equipped, inventory restored in " + elapsedMs() + " ms");
            return result(false, permissionDenied, a.getMessage(), "rolled back, nothing lost");
        } catch (Throwable t) {
            return catastrophic("rollback failed (" + a.getMessage() + " / " + t
                    + ") - press E and move the " + pieceName() + " from hotbar slot "
                    + (hotbarE + 1) + " back onto your body");
        }
    }

    private RepairBrain.NativeResult catastrophic(String message) {
        log("error", "EXE flow CATASTROPHIC: " + message);
        return result(false, permissionDenied, failReason != null ? failReason
                : "rollback incomplete", "MANUAL ACTION NEEDED: " + message);
    }

    // ------------------------------------------------------------- primitives

    private interface Condition {
        boolean holds();
    }

    private static final class Abort extends Exception {
        private static final long serialVersionUID = 1L;

        Abort(String message) {
            super(message);
        }
    }

    private void waitFor(String what, long timeoutMs, Condition cond)
            throws Abort {
        long deadline = System.currentTimeMillis() + timeoutMs;
        Minecraft mc = Minecraft.getMinecraft();
        try {
            while (!cond.holds()) {
                checkCancelled();
                requirePlayer(mc);
                if (System.currentTimeMillis() > deadline) {
                    throw new Abort("timed out waiting for: " + what);
                }
                Thread.sleep(POLL_MS);
            }
        } catch (Abort a) {
            throw a;
        } catch (InterruptedException e) {
            throw new Abort("interrupted while waiting for: " + what);
        }
    }

    private void openInventory(Minecraft mc, int invVk)
            throws Abort, HelperBridge.HelperException {
        openedScreenByUs = true;
        if (invVk > 0) {
            HelperBridge.key(invVk); // vanilla runTick: C16 + GuiInventory
        } else {
            // fallback for a mouse-bound inventory key: open it like the mod's
            // packet mode does (the swap clicks themselves still come from the exe)
            onClientThread(mc, new Runnable() {
                public void run() {
                    Minecraft m = Minecraft.getMinecraft();
                    EntityPlayerSP p = m.thePlayer;
                    if (p != null && !(m.currentScreen instanceof GuiInventory)) {
                        p.sendQueue.addToSendQueue(new net.minecraft.network.play.client.C16PacketClientStatus(
                                net.minecraft.network.play.client.C16PacketClientStatus.EnumState.OPEN_INVENTORY_ACHIEVEMENT));
                        m.displayGuiScreen(new GuiInventory(p));
                    }
                }
            }, null);
        }
    }

    private void closeInventory(Minecraft mc, int invVk)
            throws Abort, HelperBridge.HelperException {
        if (invVk > 0) {
            HelperBridge.key(invVk); // vanilla GuiInventory: close + C0D
        } else {
            onClientThread(mc, new Runnable() {
                public void run() {
                    EntityPlayerSP p = Minecraft.getMinecraft().thePlayer;
                    if (p != null && Minecraft.getMinecraft().currentScreen
                            instanceof GuiInventory) {
                        p.closeScreen();
                    }
                }
            }, null);
        }
    }

    private void openChat(Minecraft mc, int chatVk) throws HelperBridge.HelperException {
        if (chatVk > 0) {
            HelperBridge.key(chatVk);
        } else {
            onClientThread(mc, new Runnable() {
                public void run() {
                    if (Minecraft.getMinecraft().currentScreen == null) {
                        Minecraft.getMinecraft().displayGuiScreen(new GuiChat());
                    }
                }
            }, null);
        }
    }

    private int lastHoverX = -1;
    private int lastHoverY = -1;

    /**
     * Hover the armor slot and wait until the vanilla GuiContainer actually
     * shows it as hovered ({@code theSlot}) - the digit key swaps THE HOVERED
     * slot, so this is the one click-safety-critical wait. Falls back to a
     * short sleep when the field cannot be read (obfuscation change).
     */
    private void hoverArmorSlot(int x, int y) throws Abort, HelperBridge.HelperException {
        lastHoverX = x;
        lastHoverY = y;
        HelperBridge.hover(x, y);
        Field f = hoveredSlotField();
        if (f == null) {
            sleep(HOVER_FALLBACK_SLEEP_MS);
            return;
        }
        final int containerSlot = 5 + armorIndex;
        long deadline = System.currentTimeMillis() + HOVER_WAIT_MS;
        try {
            while (true) {
                checkCancelled();
                GuiScreen s = mc().currentScreen;
                Object hovered = (s instanceof GuiContainer) ? f.get(s) : null;
                if (hovered instanceof net.minecraft.inventory.Slot
                        && ((net.minecraft.inventory.Slot) hovered).slotNumber == containerSlot) {
                    return;
                }
                if (System.currentTimeMillis() > deadline) {
                    // keep going anyway - the hover most likely landed, the
                    // verify below catches the rare miss and rolls back
                    log("warn", "could not confirm the hover (theSlot="
                            + hovered + ") - continuing carefully");
                    return;
                }
                Thread.sleep(POLL_MS);
            }
        } catch (InterruptedException e) {
            throw new Abort("interrupted while hovering");
        } catch (IllegalAccessException e) {
            log("warn", "could not read the hovered slot - using timed fallback");
            sleep(HOVER_FALLBACK_SLEEP_MS);
        }
    }

    private void tapKey(int vk, String what) throws HelperBridge.HelperException {
        HelperBridge.key(vk);
        log("debug", "helper key 0x" + Integer.toHexString(vk) + " (" + what + ")");
    }

    private static Field hoveredSlotField() {
        if (!theSlotTried) {
            theSlotTried = true;
            try {
                theSlotField = ReflectionHelper.findField(GuiContainer.class,
                        "field_147006_u", "theSlot");
                theSlotField.setAccessible(true);
            } catch (Throwable t) {
                ArmorRepair.LOGGER.warn("[helper] GuiContainer.theSlot not accessible ("
                        + t + ") - using timed hover fallback");
                theSlotField = null;
            }
        }
        return theSlotField;
    }

    // ------------------------------------------------------------ state reads

    private static Minecraft mc() {
        return Minecraft.getMinecraft();
    }

    private static int heldNow(Minecraft mc) {
        return mc.thePlayer != null ? mc.thePlayer.inventory.currentItem : -1;
    }

    private boolean armorInStage(Minecraft mc) {
        if (mc.thePlayer == null) return false;
        ItemStack s = mc.thePlayer.inventory.mainInventory[hotbarE];
        return s != null && armorItem != null && Item.getIdFromItem(s.getItem()) == Item.getIdFromItem(armorItem);
    }

    private boolean armorSlotOccupied(Minecraft mc) {
        if (mc.thePlayer == null) return false;
        ItemStack s = mc.thePlayer.inventoryContainer.getSlot(5 + armorIndex).getStack();
        return s != null && armorItem != null
                && Item.getIdFromItem(s.getItem()) == Item.getIdFromItem(armorItem);
    }

    private int currentDamage(Minecraft mc) {
        if (mc.thePlayer == null) return 0;
        ItemStack s = mc.thePlayer.inventory.mainInventory[hotbarE];
        if (s == null) {
            s = mc.thePlayer.inventoryContainer.getSlot(5 + armorIndex).getStack();
        }
        return s != null ? s.getItemDamage() : 0;
    }

    /** True when the server confirmed the repair by chat reply. */
    private boolean replyConfirmed;

    private boolean repairConfirmed(Minecraft mc, int beforeDamage) {
        if (replyConfirmed) return true;
        // durability of the staged piece dropping can only come from the server
        if (armorInStage(mc)) {
            ItemStack s = mc.thePlayer.inventory.mainInventory[hotbarE];
            if (s.getItemDamage() < beforeDamage) {
                return true;
            }
        }
        return false;
    }

    private void pollReplies() {
        String raw;
        while ((raw = REPLY_QUEUE.poll()) != null) {
            String plain = RepairBrain.stripColors(raw);
            if (plain.isEmpty()) continue;
            lastReply = plain;
            if (brain.matchesSuccessPattern(plain)) {
                replyConfirmed = true;
                log("info", "server confirmed the repair: \"" + plain + "\"");
            } else if (RepairBrain.isPermissionDenial(plain)) {
                permissionDenied = true;
                failReason = "permission denied by the server: \"" + plain + "\"";
            } else if (brain.matchesFailurePattern(plain)) {
                failReason = "server refused: \"" + plain + "\"";
            }
        }
    }

    /**
     * First hotbar slot holding a SPLASH potion of healing (hotbar only - the
     * user drinks with the held item, inventory potions are useless mid-fight).
     */
    static int scanHealPotionSlot(Minecraft mc) {
        if (mc.thePlayer == null) return -1;
        for (int i = 0; i < 9; i++) {
            ItemStack s = mc.thePlayer.inventory.mainInventory[i];
            if (s == null || s.getItem() == null || !(s.getItem() instanceof ItemPotion)) continue;
            ItemPotion potion = (ItemPotion) s.getItem();
            if (!potion.isSplash(s.getMetadata())) continue;
            List<PotionEffect> effects = potion.getEffects(s);
            if (effects == null) continue;
            for (PotionEffect e : effects) {
                if (e.getPotionID() == Potion.heal.id) return i;
            }
        }
        return -1;
    }

    private int finalSlot(Minecraft mc) {
        if (cfg.preferHealPotion) {
            int heal = scanHealPotionSlot(mc);
            if (heal >= 0 && heal != hotbarE) return heal;
        }
        return originalHeld;
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Windows VK of a keybind, or -1 when it is mouse-bound/unmappable.
     * Uses direct field access (NOT reflection): the compiled references are
     * reobfuscated to SRG names by ForgeGradle, reflection would break in
     * a production client.
     */
    private static int keyOrNull(Minecraft mc, String which) {
        try {
            net.minecraft.client.settings.KeyBinding kb =
                    "chat".equals(which) ? mc.gameSettings.keyBindChat
                    : mc.gameSettings.keyBindInventory;
            return kb == null ? -1 : WinKeys.map(kb.getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int hotbarKey(int slot) {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            return WinKeys.map(mc.gameSettings.keyBindsHotbar[slot].getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void requirePlayer(Minecraft mc) throws Abort {
        if (mc.thePlayer == null || mc.theWorld == null || mc.thePlayer.isDead) {
            throw new Abort("player inactive (death/disconnect/world change)");
        }
    }

    private void checkCancelled() throws Abort {
        if (cancelled.get()) throw new Abort("cancelled by the host");
    }

    private static void sleep(long ms) throws Abort {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new Abort("interrupted");
        }
    }

    /** True when running on the Minecraft client thread (its name is fixed). */
    static boolean isClientThread() {
        return "Client thread".equals(Thread.currentThread().getName());
    }

    private <T> T onClientThread(Minecraft mc, Callable<T> task, T fallback) {
        if (isClientThread()) {
            try {
                return task.call();
            } catch (Exception e) {
                return fallback;
            }
        }
        try {
            FutureTask<T> future = new FutureTask<T>(task);
            mc.addScheduledTask(future);
            return future.get(800, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return fallback;
        }
    }

    private void onClientThread(Minecraft mc, Runnable task, Void marker) {
        if (isClientThread()) {
            task.run();
            return;
        }
        try {
            FutureTask<Void> future = new FutureTask<Void>(task, null);
            mc.addScheduledTask(future);
            future.get(800, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }

    private String elapsedMs() {
        return String.valueOf((System.nanoTime() - startedAt) / 1000000L);
    }

    private String pieceName() {
        return RepairBrain.PIECE_NAMES[armorIndex];
    }

    private RepairBrain.NativeResult result(boolean success, boolean permissionPass,
                                            String failReason, String note) {
        return new RepairBrain.NativeResult(success, permissionPass, sawDurabilityDrop,
                failReason, lastReply, note);
    }

    private static void log(String level, String message) {
        String line = "[exe] " + message;
        if ("warn".equals(level)) ArmorRepair.LOGGER.warn(line);
        else if ("error".equals(level)) ArmorRepair.LOGGER.error(line);
        else if ("debug".equals(level)) ArmorRepair.LOGGER.debug(line);
        else ArmorRepair.LOGGER.info(line);
    }
}
