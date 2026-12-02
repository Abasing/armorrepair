package net.zaminmc.armorrepair.helper;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.inventory.Slot;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.ItemPotion;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;

import org.lwjgl.input.Keyboard;

import net.zaminmc.armorrepair.ArmorRepair;
import net.zaminmc.armorrepair.ArmorRepairConfig;
import net.zaminmc.armorrepair.RepairBrain;
import net.minecraftforge.fml.relauncher.ReflectionHelper;

/**
 * v4.1.0 EXE-mode repair flow. Runs on the background "ArmorRepair-Native"
 * executor while the {@link RepairBrain} waits in its NATIVE state. The mod
 * is ONLY the coordinator here: it reads state, tells the helper what to do
 * and verifies every step afterwards - it never performs a game-visible
 * action itself (no packets, no displayGuiScreen, no closeScreen).
 *
 * EVERY game-visible action is REAL input delivered by the external
 * ArmorRepairHelper exe:
 *
 *   1. inventory key -> the vanilla runTick E-key path opens the inventory
 *                      screen (C16 OPEN_INVENTORY + GuiInventory); the
 *                      handler's GuiOpenEvent swap makes it a guarded screen
 *   2. cursor move   -> SendInput absolute move onto the armor slot (a REAL
 *                      input event; v3's posted WM_MOUSEMOVE never moved the
 *                      GUI cursor - see the helper source header)
 *   3. hover VERIFY  -> GuiContainer.theSlot must equal the armor slot
 *                      BEFORE any key is pressed; an unverified hover is a
 *                      hard abort, never a warning (v3 "continued carefully"
 *                      and pressed the digit anyway - that is how inventory
 *                      items ended up in the hotbar)
 *   4. digit key     -> vanilla GuiContainer.checkHotbarKeys swaps THE
 *                      HOVERED (verified!) slot with the hotbar slot
 *   5. inventory key -> the vanilla GuiContainer close path (C0D
 *                      CloseWindow through EntityPlayerSP.closeScreen)
 *   6. digit key     -> vanilla hotbar select + C09 HeldItemChange
 *   7. chat key      -> the vanilla runTick T-key path opens the chat box
 *   8. WM_CHAR text  -> vanilla GuiChat types the repair command; the field
 *                      is READ BACK and must match exactly before Enter
 *   9. Enter         -> vanilla sends C01 ChatMessage
 *  10. repair confirmed by the server's chat reply or durability sync
 *  11. steps 1-5 again -> the piece is swapped back onto the armor slot
 *  12. final digit   -> selects the splash potion of healing (if one is in
 *                      the hotbar) or the previously held slot; the player's
 *                      cursor is restored to where it was
 *
 * Click safety (guardInput): while the flow's own screens are open, the
 * player's clicks are dead and their keys are swallowed except the escape
 * keys - see {@link GuardedScreens} and {@link InputGuard}. The screens are
 * opened by the EXE with real key presses; ArmorRepairHandler.onGuiOpen
 * swaps them for their guarded twins at open time.
 *
 * Speed comes from state-aware polling (5 ms) instead of fixed tick delays:
 * the whole armor-off window is typically a few hundred milliseconds.
 */
public final class NativeFlow implements Runnable {

    /** Chat lines the handler captured; polled for the repair confirmation. */
    public static final ConcurrentLinkedQueue<String> REPLY_QUEUE = new ConcurrentLinkedQueue<String>();

    /** GuiContainer.theSlot (hovered slot) - SRG name first, then MCP name. */
    private static Field theSlotField;
    private static boolean theSlotTried;

    /** GuiChat.inputField (vanilla chat, read back when the player's own chat
     *  box is the one open) - SRG name first, then MCP name. */
    private static Field chatFieldField;
    private static boolean chatFieldTried;

    private static final long SCREEN_WAIT_MS = 900;
    private static final long ACTION_WAIT_MS = 450;
    /** Total budget for aiming + verifying the hover before a hard abort. */
    private static final long HOVER_VERIFY_MS = 450;
    /** Budget for the typed command to appear in the chat input field. */
    private static final long TYPE_VERIFY_MS = 450;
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
    /** True while the flow guards its screens (config guardInput). */
    private final boolean guard;

    private final long startedAt = System.nanoTime();
    private boolean armorMoved;
    private String failReason;
    private String lastReply;
    private boolean permissionDenied;
    private boolean sawDurabilityDrop;
    /**
     * Set when a number-key swap landed on the wrong slot (the player's
     * cursor moved between the verified hover and the key press): the note
     * tells the player exactly how to put the item back by hand.
     */
    private String misfireNote;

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
        this.guard = ArmorRepairConfig.guardInput;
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
        cleanupQuietly();
        if (listener != null) listener.onNativeFinished(result);
    }

    /**
     * Every exit path lands here: guard down, the player's cursor restored,
     * and any screen the FLOW opened closed (never a screen the player opened
     * themselves - those are never our guarded classes).
     */
    private void cleanupQuietly() {
        InputGuard.end();
        try {
            HelperBridge.restoreCursor();
        } catch (Throwable ignored) {
            // best effort - the helper may already be gone
        }
        try {
            final Minecraft mc = Minecraft.getMinecraft();
            // v4.1.0: close a leftover flow screen through the EXE (real
            // key press); closeFlowScreen only falls back to a mod-side
            // close when the helper is dead
            closeFlowScreen(mc);
        } catch (Throwable ignored) {
            // best effort
        }
    }

    private RepairBrain.NativeResult execute() throws Abort, HelperBridge.HelperException {
        Minecraft mc = Minecraft.getMinecraft();

        // ---- prepare ------------------------------------------------------
        requirePlayer(mc);
        String err = HelperBridge.ensureAlive();
        if (err != null) throw new Abort("helper unavailable: " + err);

        // the staging slot's key must be a keyboard key the exe can post
        int hotVk = hotbarKey(hotbarE);
        int hotLwjgl = hotbarKeyLwjgl(hotbarE);
        if (hotVk < 0 || hotLwjgl < 0) throw new Abort("hotbar slot " + (hotbarE + 1)
                + " is bound to a mouse button - cannot select it with the helper");

        int beforeDamage = currentDamage(mc);

        // wait until the player has no screen open (they may just have closed chat)
        waitFor("no screen open", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen == null;
            }
        });

        if (guard) InputGuard.begin();
        HelperBridge.saveCursor(); // the player's cursor is put back at the end

        log("info", "EXE flow: " + pieceName() + " -> hotbar " + hotbarE
                + " (verified hover + digit swap, cursor is restored afterwards)");

        // ---- phase A: armor -> hotbar (inventory, verified hover, digit) --
        swapWithArmorSlot(mc, false, hotVk, hotLwjgl);

        // ---- phase B: select the piece, open chat, type, send -------------
        if (heldNow(mc) != hotbarE) {
            HelperBridge.key(hotVk); // no screen open: vanilla hotbar select + C09
            final int expect = hotbarE;
            waitFor("armor held", ACTION_WAIT_MS, new Condition() {
                public boolean holds() {
                    return heldNow(mc()) == expect;
                }
            });
        }
        typeRepairCommand(mc);

        // ---- phase C: wait for the server to confirm the repair -----------
        long timeoutMs = Math.max(20, cfg.repairTimeoutTicks) * 50L;
        long enterAt = System.currentTimeMillis();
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
        swapWithArmorSlot(mc, true, hotVk, hotLwjgl);

        // ---- phase E: select the splash healing potion (or previous slot) -
        int target = finalSlot(mc);
        String targetNote;
        if (target >= 0 && heldNow(mc) != target) {
            int vk = hotbarKey(target);
            if (vk >= 0) {
                HelperBridge.key(vk); // no screen open: vanilla hotbar select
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

    // ------------------------------------------------------- verified swap

    /**
     * One verified swap between the armor slot and the staging hotbar slot:
     * open our (guarded) inventory, aim the cursor at the armor slot, VERIFY
     * the hover, press the digit, wait for the swap to land (with a precise
     * diagnosis - and a misfire note - when it does not), close the screen.
     *
     * @param restore true for the armor-back phase (hotbar -> armor slot)
     */
    private void swapWithArmorSlot(Minecraft mc, boolean restore, int hotVk, int hotLwjgl)
            throws Abort, HelperBridge.HelperException {
        final String tag = restore ? " (restore)" : "";
        openOwnInventory(mc);
        waitFor("inventory screen" + tag, SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen instanceof GuiInventory;
            }
        });

        // the slot content must still be what the flow expects before aiming
        if (restore) {
            if (!armorInStage(mc)) {
                throw new Abort("the " + pieceName() + " left hotbar " + (hotbarE + 1)
                        + " before the restore - move it back by hand");
            }
        } else {
            if (!armorSlotOccupied(mc)) {
                throw new Abort("the " + pieceName() + " is no longer equipped");
            }
        }

        int containerSlot = 5 + armorIndex;
        pressVerifiedDigit(mc, containerSlot, hotVk, hotLwjgl, restore);

        if (!restore) {
            waitArmorMovedToStage(mc);
            armorMoved = true;
        } else {
            waitArmorBackOnBody(mc, containerSlot, hotVk, hotLwjgl);
            armorMoved = false;
        }

        closeOwnInventory(mc);
        waitFor("inventory closed" + tag, SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen == null;
            }
        });
    }

    /**
     * THE click-safety-critical method: aim the cursor at the armor slot and
     * press the staging slot's digit key - but ONLY after the vanilla
     * GuiContainer itself confirms the armor slot as the hovered one
     * ({@code theSlot}). The digit swaps THE HOVERED SLOT; an unverified
     * hover is a hard abort with nothing pressed (the 3.0.0 postmortem: the
     * old "continuing carefully" fallback is what dumped inventory items into
     * the hotbar).
     */
    private void pressVerifiedDigit(Minecraft mc, int containerSlot, int hotVk, int hotLwjgl,
                                    boolean restore) throws Abort, HelperBridge.HelperException {
        Field field = hoveredSlotField();
        if (field == null) {
            throw new Abort("cannot verify the hover on this client (GuiContainer.theSlot "
                    + "not accessible) - refusing to press any key");
        }
        long deadline = System.currentTimeMillis() + HOVER_VERIFY_MS;
        while (true) {
            // fresh geometry on every attempt: the window may move or be
            // resized between attempts (the live 3.0.0 log showed exactly
            // that, one slot-sized drift per attempt)
            int[] target = hoverTarget(mc, containerSlot);
            HelperBridge.hover(target[0], target[1]);
            log("debug", "hover target screen " + target[0] + "," + target[1]
                    + " (armor slot " + containerSlot + ")");
            try {
                long attemptDeadline = System.currentTimeMillis() + 200;
                while (System.currentTimeMillis() < attemptDeadline) {
                    checkCancelled();
                    GuiScreen s = mc().currentScreen;
                    Object hovered = s instanceof GuiContainer ? field.get(s) : null;
                    if (hovered instanceof Slot
                            && ((Slot) hovered).slotNumber == containerSlot) {
                        // verified - announce the key to the guard and post it
                        if (guard) InputGuard.expectKey(hotLwjgl);
                        HelperBridge.key(hotVk);
                        log("debug", "hover verified, digit " + (hotbarE + 1)
                                + (restore ? " pressed (restore)" : " pressed"));
                        return;
                    }
                    Thread.sleep(POLL_MS);
                }
            } catch (InterruptedException e) {
                throw new Abort("interrupted while verifying the hover");
            } catch (IllegalAccessException e) {
                throw new Abort("could not read the hovered slot - refusing to press any key");
            }
            if (System.currentTimeMillis() > deadline) {
                GuiScreen s = mc().currentScreen;
                Object hovered = null;
                try {
                    hovered = s instanceof GuiContainer ? field.get(s) : null;
                } catch (IllegalAccessException ignored) {
                }
                throw new Abort("could not aim the cursor at the " + pieceName()
                        + " slot (the game shows " + (hovered instanceof Slot
                                ? "slot " + ((Slot) hovered).slotNumber : "no slot")
                        + " as hovered) - nothing was pressed, nothing was moved");
            }
        }
    }

    /**
     * Screen-space target for a container slot, anchored to the LIVE slot
     * position of the open inventory (never to a hardcoded layout): GUI
     * coordinates from {@code Slot.xDisplayPosition} + the exact
     * {@code guiLeft = (width - 176) / 2} arithmetic GuiContainer.initGui
     * uses, converted to SCREEN pixels with the window rect from the helper
     * ({@code MHOVER} takes screen coordinates for its SendInput move).
     */
    private int[] hoverTarget(Minecraft mc, final int containerSlot)
            throws Abort, HelperBridge.HelperException {
        int[] rect = HelperBridge.winRect();
        if (rect[4] == 1) throw new Abort("the Minecraft window is minimized - deferring");
        int[] guiPoint = onClientThread(mc, new Callable<int[]>() {
            public int[] call() {
                GuiScreen s = mc().currentScreen;
                if (!(s instanceof GuiContainer)) return null;
                Slot slot = ((GuiContainer) s).inventorySlots.getSlot(containerSlot);
                int guiLeft = (s.width - 176) / 2;  // GuiContainer.initGui arithmetic
                int guiTop = (s.height - 166) / 2;  // for the 176x166 GuiInventory
                return new int[]{
                        guiLeft + slot.xDisplayPosition + 8,   // slot center (16x16 art)
                        guiTop + slot.yDisplayPosition + 8,
                        s.width, s.height};
            }
        }, null);
        if (guiPoint == null) throw new Abort("the inventory screen closed before the hover");
        float px = rect[2] / (float) guiPoint[2];  // real client pixels per GUI pixel
        float py = rect[3] / (float) guiPoint[3];
        return new int[]{
                rect[0] + Math.round(guiPoint[0] * px),
                rect[1] + Math.round(guiPoint[1] * py)};
    }

    /**
     * Wait for the armor to land in the staging slot after the digit press -
     * and on timeout DIAGNOSE the state instead of reporting a bare timeout:
     * a foreign item in the staging slot means the swap hit the slot under
     * the player's cursor (they moved mid-press); a still-equipped piece
     * means the server refused the swap. Both are safe, both get a precise
     * message.
     */
    private void waitArmorMovedToStage(Minecraft mc) throws Abort {
        long deadline = System.currentTimeMillis() + ACTION_WAIT_MS;
        while (true) {
            checkCancelled();
            requirePlayer(mc);
            if (armorInStage(mc)) return;
            if (System.currentTimeMillis() > deadline) break;
            sleep(POLL_MS);
        }
        ItemStack stage = mc.thePlayer == null ? null
                : mc.thePlayer.inventory.mainInventory[hotbarE];
        if (stage != null) {
            misfireNote = "MANUAL: the swap hit the slot under your cursor - hotbar "
                    + (hotbarE + 1) + " now holds " + stage.getDisplayName() + ". Open the "
                    + "inventory, hover the empty slot the item came from and press "
                    + (hotbarE + 1) + " to put it back (the " + pieceName()
                    + " is still equipped).";
            throw new Abort("the number-key swap hit a different slot");
        }
        if (armorSlotOccupied(mc)) {
            throw new Abort("the server did not apply the swap (the " + pieceName()
                    + " is still equipped and hotbar " + (hotbarE + 1) + " is empty)");
        }
        throw new Abort("the " + pieceName() + " is neither equipped nor in hotbar "
                + (hotbarE + 1) + " - the server moved it somewhere else?");
    }

    /**
     * Wait for the armor to be back on the body; the digit is re-aimed and
     * re-pressed once when it went missing in action before the flow gives up.
     */
    private void waitArmorBackOnBody(Minecraft mc, int containerSlot, int hotVk, int hotLwjgl)
            throws Abort, HelperBridge.HelperException {
        long deadline = System.currentTimeMillis() + ACTION_WAIT_MS;
        while (true) {
            checkCancelled();
            requirePlayer(mc);
            if (armorSlotOccupied(mc) && !armorInStage(mc)) return;
            if (System.currentTimeMillis() > deadline) break;
            sleep(POLL_MS);
        }
        if (armorInStage(mc) && !armorSlotOccupied(mc)
                && mc.currentScreen instanceof GuiInventory) {
            log("warn", "the restore digit did not land - aiming and pressing it once more");
            pressVerifiedDigit(mc, containerSlot, hotVk, hotLwjgl, true);
            waitFor("armor back in its slot (retry)", ACTION_WAIT_MS, new Condition() {
                public boolean holds() {
                    return armorSlotOccupied(mc()) && !armorInStage(mc());
                }
            });
            return;
        }
        throw new Abort("the " + pieceName() + " did not return to its armor slot");
    }

    // ------------------------------------------------------ screens + chat

    /**
     * Open the player's own inventory with the REAL inventory key press
     * through the helper exe (v4.1.0: the mod never opens screens itself -
     * it only coordinates). The vanilla runTick E-key path runs unmodified:
     * C16 OPEN_INVENTORY_ACHIEVEMENT goes out and displayGuiScreen(new
     * GuiInventory) fires GuiOpenEvent, where the handler swaps in the
     * GuardedInventory while a flow is active.
     */
    private void openOwnInventory(Minecraft mc) throws Abort, HelperBridge.HelperException {
        final int vk = inventoryKeyVk();
        if (vk < 0) {
            throw new Abort("the inventory key is bound to a mouse button or unmappable -"
                    + " rebind it to a keyboard key (Options > Controls)");
        }
        waitScreenClear(mc, "before opening the inventory");
        HelperBridge.key(vk);
        log("debug", "inventory key posted through the helper (vanilla E-key open path)");
    }

    /**
     * Close it with the real inventory key press: the vanilla
     * GuiContainer.keyTyped close path (EntityPlayerSP.closeScreen -> C0D
     * CloseWindow). The guarded screen always lets the inventory key
     * through - it is the player's panic button too.
     */
    private void closeOwnInventory(Minecraft mc) throws Abort, HelperBridge.HelperException {
        final int vk = inventoryKeyVk();
        if (vk < 0) {
            throw new Abort("the inventory key became unmappable mid-flow");
        }
        HelperBridge.key(vk);
        log("debug", "inventory key posted through the helper (vanilla close path)");
    }

    /**
     * Open the chat with the real chat key press through the helper exe -
     * the vanilla runTick T-key path (displayGuiScreen(new GuiChat)), which
     * the handler's GuiOpenEvent swap turns into the guarded chat while a
     * flow is active.
     */
    private void openOwnChat(Minecraft mc) throws Abort, HelperBridge.HelperException {
        final int vk = chatKeyVk();
        if (vk < 0) {
            throw new Abort("the chat key is bound to a mouse button or unmappable -"
                    + " rebind it to a keyboard key (Options > Controls)");
        }
        HelperBridge.key(vk);
        log("debug", "chat key posted through the helper (vanilla T-key open path)");
    }

    /**
     * Open the chat (real key press), type the command with REAL WM_CHAR
     * input, verify the input field holds EXACTLY the command, then press a
     * real Enter. The field read-back is the typing check: if the characters
     * never landed (or the player's typing corrupted them) nothing is sent
     * and the flow aborts cleanly instead of leaking a garbage command to
     * the server.
     */
    private void typeRepairCommand(Minecraft mc) throws Abort, HelperBridge.HelperException {
        openOwnChat(mc);
        waitFor("chat screen", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen instanceof GuiChat;
            }
        });

        if (guard) InputGuard.expectText(cfg.command);
        HelperBridge.type(cfg.command);

        // the input field must hold EXACTLY the command before Enter goes
        // out - this is the typing check (and the packet-level safety net:
        // a corrupted line is never sent)
        final String command = cfg.command;
        long deadline = System.currentTimeMillis() + TYPE_VERIFY_MS;
        while (true) {
            checkCancelled();
            requirePlayer(mc);
            String field = chatText(mc);
            if (command.equals(field)) break;
            if (System.currentTimeMillis() > deadline) {
                throw new Abort("the typed command did not land in the chat field"
                        + (field == null ? " (field unreadable)" : " (field: \"" + field
                                + "\", expected \"" + command + "\")") + " - nothing was sent");
            }
            sleep(POLL_MS);
        }

        if (guard) InputGuard.expectKey(Keyboard.KEY_RETURN);
        HelperBridge.pressEnter();
        long softDeadline = System.currentTimeMillis() + 400;
        while (mc.currentScreen != null && System.currentTimeMillis() < softDeadline) {
            checkCancelled();
            requirePlayer(mc);
            sleep(POLL_MS);
        }
        if (mc.currentScreen instanceof GuiChat) {
            log("debug", "the first Enter did not close the chat - sending it again");
            if (guard) InputGuard.expectKey(Keyboard.KEY_RETURN);
            HelperBridge.pressEnter();
        }
        waitFor("chat closed", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return mc().currentScreen == null;
            }
        });
        InputGuard.noteSentCommand(cfg.command);
        log("debug", "command sent and chat closed: " + cfg.command);
    }

    /** The live text of the flow's chat screen (client thread read). */
    private static String chatText(Minecraft mc) {
        GuiScreen s = mc.currentScreen;
        if (s instanceof GuardedScreens.GuardedChat) {
            return ((GuardedScreens.GuardedChat) s).inputText();
        }
        if (s instanceof GuiChat) {
            // the player's own chat box is open (rare race) - read the
            // vanilla field directly: SRG name first, then MCP name
            Field f = vanillaChatField();
            if (f != null) {
                try {
                    Object tf = f.get(s);
                    return tf instanceof GuiTextField ? ((GuiTextField) tf).getText() : null;
                } catch (IllegalAccessException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Field vanillaChatField() {
        if (!chatFieldTried) {
            chatFieldTried = true;
            try {
                chatFieldField = ReflectionHelper.findField(GuiChat.class,
                        "field_146415_a", "inputField");
                chatFieldField.setAccessible(true);
            } catch (Throwable t) {
                chatFieldField = null;
            }
        }
        return chatFieldField;
    }

    /**
     * Close any screen the flow has open - through the exe with a real key
     * press (inventory key for inventory screens, ESC for chat); the
     * mod-side close only runs as a last-resort fallback when the helper is
     * dead (leaving a guarded screen up would be worse).
     *
     * @return true when no GuiInventory/GuiChat is left open afterwards
     */
    private boolean closeFlowScreen(Minecraft mc) {
        GuiScreen s = mc.currentScreen;
        if (!(s instanceof GuiInventory) && !(s instanceof GuiChat)) {
            return true; // nothing of ours is open
        }
        boolean chat = s instanceof GuiChat;
        try {
            if (HelperBridge.isAlive()) {
                int vk = chat ? 0x1B : inventoryKeyVk(); // ESC closes chat, E closes inventory
                if (vk > 0) {
                    HelperBridge.key(vk);
                    long deadline = System.currentTimeMillis() + 500;
                    while (mc.currentScreen != null && System.currentTimeMillis() < deadline) {
                        sleepQuiet(10);
                    }
                    if (mc.currentScreen == null) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // fall through to the mod-side emergency close
        }
        // LAST RESORT (helper dead): the mod closes the screen itself. This
        // is a safety restore, not a gameplay action - the vanilla close
        // path is used so the packets stay identical.
        onClientThread(mc, new Runnable() {
            public void run() {
                Minecraft m = Minecraft.getMinecraft();
                GuiScreen cur = m.currentScreen;
                if (cur instanceof GuiChat) {
                    m.displayGuiScreen(null);      // chat close sends nothing
                } else if (cur instanceof GuiInventory && m.thePlayer != null) {
                    m.thePlayer.closeScreen();     // C0D CloseWindow(0)
                }
            }
        }, null);
        log("warn", "a screen was closed mod-side as an emergency (the helper exe"
                + " could not do it) - this is the only mod-side screen action");
        return mc.currentScreen == null;
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
                closeFlowScreen(mc);
                if (misfireNote != null) {
                    log("warn", "EXE flow failed before the armor moved: " + a.getMessage());
                    return result(false, permissionDenied, a.getMessage(), misfireNote);
                }
                log("warn", "EXE flow failed before the swap (" + a.getMessage() + ") - nothing to undo");
                return result(false, permissionDenied, a.getMessage(), "nothing was moved");
            }
            if (!armorInStage(mc)) {
                return catastrophic(a.getMessage() + " - and the " + pieceName()
                        + " is neither equipped nor in hotbar slot " + (hotbarE + 1)
                        + "; check your inventory");
            }

            // our own screen closes immediately; a screen the PLAYER opened
            // gets a moment to be closed by them
            if (mc.currentScreen instanceof GuardedScreens.GuardedInventory
                    || mc.currentScreen instanceof GuardedScreens.GuardedChat) {
                closeFlowScreen(mc);
            } else {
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
            }

            String err = HelperBridge.ensureAlive();
            if (err != null) {
                return catastrophic("helper exe unavailable for the rollback (" + err
                        + "); press E and move the " + pieceName() + " from hotbar slot "
                        + (hotbarE + 1) + " back onto your body");
            }
            int hotVk = hotbarKey(hotbarE);
            int hotLwjgl = hotbarKeyLwjgl(hotbarE);
            if (hotVk < 0 || hotLwjgl < 0) {
                return catastrophic("the hotbar keybinding changed mid-flow; press E and move "
                        + "the " + pieceName() + " from hotbar slot " + (hotbarE + 1)
                        + " back onto your body");
            }
            swapWithArmorSlot(mc, true, hotVk, hotLwjgl);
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

    private static Field hoveredSlotField() {
        if (!theSlotTried) {
            theSlotTried = true;
            try {
                theSlotField = ReflectionHelper.findField(GuiContainer.class,
                        "field_147006_u", "theSlot");
                theSlotField.setAccessible(true);
            } catch (Throwable t) {
                ArmorRepair.LOGGER.warn("[helper] GuiContainer.theSlot not accessible ("
                        + t + ") - exe flows cannot verify hovers and will refuse to run");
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
     * Windows VK of a hotbar slot's keybind, or -1 when it is
     * mouse-bound/unmappable. Uses direct field access (NOT reflection): the
     * compiled references are reobfuscated to SRG names by ForgeGradle,
     * reflection would break in a production client.
     */
    private static int hotbarKey(int slot) {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            return WinKeys.map(mc.gameSettings.keyBindsHotbar[slot].getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Windows VK of the player's INVENTORY keybind (what the helper presses
     * to open and close the inventory screen through the vanilla paths), or
     * -1 when it is mouse-bound/unmappable. Direct field access, so the
     * reobfuscation to SRG names keeps it working in production.
     */
    static int inventoryKeyVk() {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            return WinKeys.map(mc.gameSettings.keyBindInventory.getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    /** The LWJGL keycode of the inventory keybind (guard announcements). */
    static int inventoryKeyLwjgl() {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            int code = mc.gameSettings.keyBindInventory.getKeyCode();
            return code > 0 ? code : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Windows VK of the player's CHAT keybind (what the helper presses to
     * open the chat box through the vanilla T-key path), or -1 when it is
     * mouse-bound/unmappable.
     */
    static int chatKeyVk() {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            return WinKeys.map(mc.gameSettings.keyBindChat.getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    /**
     * Wait until the player has no screen open (the exe's open-key presses
     * only open screens from the in-game state; a screen the player just
     * opened gets a brief moment to close first). A clean abort names the
     * blocking screen when it stays open.
     */
    private void waitScreenClear(Minecraft mc, String what) throws Abort {
        long deadline = System.currentTimeMillis() + 600;
        while (mc.currentScreen != null) {
            checkCancelled();
            requirePlayer(mc);
            if (System.currentTimeMillis() > deadline) {
                String s = mc.currentScreen.getClass().getSimpleName();
                throw new Abort("a screen is blocking the flow (" + what + "): " + s
                        + " - close it first, then press the repair key again");
            }
            sleep(POLL_MS);
        }
    }

    /** The LWJGL keycode of a hotbar slot's keybind (for guard announcements). */
    private static int hotbarKeyLwjgl(int slot) {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            int code = mc.gameSettings.keyBindsHotbar[slot].getKeyCode();
            return code > 0 ? code : -1;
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
