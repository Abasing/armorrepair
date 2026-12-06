package net.zaminmc.armorrepair.helper;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.zaminmc.armorrepair.ArmorRepairConfig;
import net.zaminmc.armorrepair.RepairBrain;

/**
 * v4.2.2 EXE-mode repair flow - the pure engine. Runs on the background
 * "ArmorRepair-Native" executor while the {@link RepairBrain} waits in its
 * NATIVE state. This class has NO Minecraft imports: everything it needs to
 * know comes through {@link GamePort} and everything it does goes through
 * {@link HelperLink} - which is what allows the headless end-to-end test to
 * run the REAL flow logic against a faithful simulator of the vanilla
 * 1.8.9 mechanics (see headless/).
 *
 * THE DIVISION OF LABOR (the server owner's architecture):
 *   - the MOD is only the coordinator - it reads state, plans, tells the
 *     helper what to do and verifies every step afterwards;
 *   - the HELPER EXE performs EVERY game-visible action at the OS level as
 *     real input; the vanilla client code builds and sends every packet
 *     itself (transaction ids included).
 *
 * v4.3.1 RESTORATION VERIFICATION + OCCUPIED-STAGING SWAP:
 *   - the wear-back result carries worn=true only after the synced view
 *     confirmed the piece back on the body AND the staging slot empty -
 *     the brain re-verifies against a fresh snapshot before saying success;
 *   - with the staging slot occupied and NO empty hotbar slot the flow
 *     swaps the armor DIRECTLY with the occupier (the plain number-key
 *     swap; vanilla relocates the occupier to the first free inventory
 *     slot, or pure-swaps same-type armor). A completely full inventory
 *     makes the click a clean no-op - the waitArmorMovedToStage diagnosis
 *     reports "no free slot - nothing was moved" instead of a misfire.
 *
 * v4.2.2 HOLD-ONLY FLOW - the sequence, all of it real input through the
 * exe, ENDS at the hold:
 *
 *   1. inventory key -> the vanilla runTick E-key path opens the inventory
 *                      screen (C16 OPEN_INVENTORY + GuiInventory); the
 *                      handler's GuiOpenEvent swap makes it a guarded screen
 *   2. cursor move   -> SendInput absolute move onto the armor slot (a REAL
 *                      input event; v3's posted WM_MOUSEMOVE never moved the
 *                      GUI cursor - see the helper source header)
 *   3. hover VERIFY  -> the game's own hovered-slot field must equal the
 *                      armor slot BEFORE any key is pressed; an unverified
 *                      hover is a hard abort, never a warning (v3 "continued
 *                      carefully" and pressed the digit anyway - that is how
 *                      inventory items ended up in the hotbar)
 *   4. digit key     -> vanilla GuiContainer.checkHotbarKeys swaps THE
 *                      HOVERED (verified!) slot with the hotbar slot
 *   5. inventory key -> the vanilla GuiContainer close path (C0D
 *                      CloseWindow through EntityPlayerSP.closeScreen)
 *   6. digit key     -> vanilla hotbar select + C09 HeldItemChange: the
 *                      piece is HELD in the player's hand
 *
 *                      ...and THAT IS ALL. Nothing else is pressed: no
 *                      macro key, no command, no reply is read, nothing
 *                      is swapped back and no potion is selected - the
 *                      player repairs the piece themselves (v4.2.2).
 * THAT IS ALL (v4.2.2). The 4.2.1 command stage is gone: on the live
 * server the mod-sent command never repaired the mod-held piece (a
 * ghost-item desync between the swap / held-change / command inside one
 * tick batch), while the same command always worked when the PLAYER held
 * the piece by hand. The fix that cannot race: send nothing. The player
 * repairs the piece themselves (their macro key press or chat - the
 * macro key is THEIR manual repair key now) and re-equips it when done.
 *
 * v4.3.0 REPAIR AUTOMATION - the sequence gains three phases, all of them
 * still real input through the exe:
 *
 *   0. (staging occupied) hotbar<->hotbar swap: the configured repairSlot's
 *      stack is moved to the last empty hotbar slot - verified hover on the
 *      staging slot, the fallback digit pressed over it. A deterministic
 *      relocation the player is told about (the vanilla getFirstEmptyStack
 *      jump is never left to chance).
 *   7. WATCH: the piece is held; the flow polls the synced durability until
 *      the player's macro repair lands (damage drops) or the wait times out
 *      (repairWaitTicks). No key is pressed in this phase.
 *   8. WEAR-BACK: the restore swap (hotbar -> armor slot, the rollback
 *      machinery), the staging slot's stack is returned to its slot, the
 *      previously held slot is selected again.
 *
 * v4.4.1 THE VERIFIED SEND (semi/full modes): the macro-key taps of the
 * double send are no longer blind. Every send is confirmed through the
 * {@link MacroSend} marker (the tick drain records the exact command it
 * sent); when the posted press does not land within the verify window
 * (the live 4.2.0-17 environment: OptiFine/5zig/mkb eat the no-screen
 * keybind tick), the flow recovers through the port's direct-mirror
 * fallback ({@code GamePort.directSendCommand} - the identical chat-Enter
 * packet on the client thread, the drain-vs-fallback race closed both
 * ways). The LIVE macro keybind is read through {@code GamePort.macroKeyVk}
 * at send time (a mid-session rebind without a config reload cannot send
 * the flow's command to a dead key), and a mouse-bound macro key - the
 * old dead-end warn plus a guaranteed timeout watch - now sends the
 * command directly through the same mirror instead of waiting three
 * seconds for a repair only the player could make. A foreign or changed
 * command in the verify window is never confirmed and never piled on
 * (the exact-string contract).
 *
 * Click safety (guardInput): while the flow's own screens are open, the
 * player's clicks are dead and their keys are swallowed except the escape
 * keys - see {@link GuardedScreens} and {@link InputGuard}. The screens are
 * opened by the EXE with real key presses; ArmorRepairHandler.onGuiOpen
 * swaps them for their guarded twins at open time. The WATCH phase has no
 * screens open and presses nothing - the player's macro key reaches the
 * game untouched.
 *
 * Speed comes from state-aware polling (5 ms) instead of fixed tick delays:
 * the whole armor-off window is typically a few hundred milliseconds.
 */
public final class NativeFlow implements Runnable {

    private static final Logger LOG = LogManager.getLogger("ArmorRepair");

    /**
     * Chat lines the handler captured. v4.2.2: the hold-only flow sends no
     * command and reads no replies - the queue is kept because the handler
     * still feeds it (debug logging) and the contract stays stable.
     */
    public static final ConcurrentLinkedQueue<String> REPLY_QUEUE = new ConcurrentLinkedQueue<String>();

    private static final long SCREEN_WAIT_MS = 900;
    private static final long ACTION_WAIT_MS = 450;
    /** Total budget for aiming + verifying the hover before a hard abort. */
    private static final long HOVER_VERIFY_MS = 450;
    private static final long POLL_MS = 5;
    private static final long ROLLBACK_SCREEN_WAIT_MS = 3000;
    /**
     * v4.4.0: the gap between the two sends in semi/full mode.
     * The first command can land as the ghost-item no-op (the server has
     * not caught up with the held-item change); the second one, sent after
     * this gap against the settled sync, repairs. When the first send DID
     * repair the piece (the damage drops during the gap) the second send is
     * skipped - the same rule as the packet path's S_SEND. The gap starts at
     * the first send's key press, so a send that needed the direct-mirror
     * fallback does not extend it.
     */
    private static final long SEND_GAP_MS = 750;
    /**
     * v4.4.1: how long a send's MacroSend verification waits for the tick
     * drain to confirm the exact command (the drain runs every 50 ms tick;
     * the posted press lands within one or two). The v4.2.1 window - on its
     * expiry the direct-mirror fallback fires once, and a still-refused
     * send aborts the flow with the drain's stage diagnostics.
     */
    private static final long MACRO_VERIFY_MS = 450;

    public interface Listener {
        /** Called exactly once when the flow ends (executor thread). */
        void onNativeFinished(RepairBrain.NativeResult result);
    }

    private final RepairBrain brain;
    private final GamePort port;
    private final HelperLink link;
    private final int armorIndex;      // 0=helmet..3=boots
    private final int hotbarE;         // the staging hotbar slot (the configured repairSlot)
    private final int fallbackSlot;    // v4.3.0: empty hotbar slot the staging slot's stack moved to (-1 = none)
    private final RepairBrain.ItemView displacedView; // v4.3.0: the stack that was in the staging slot (null = empty)
    private final int originalHeld;    // hotbar index the player had selected
    private final int armorItemId;     // the item id of the piece being repaired
    private final Listener listener;
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    /**
     * v4.3.1: true when the flow swaps the armor DIRECTLY with the OCCUPIED
     * staging slot (the staging slot held a stack and there was no empty
     * hotbar slot to relocate it to). The digit press over the armor slot is
     * then EXPECTED to displace the occupier (vanilla moves it to the first
     * free inventory slot, or pure-swaps same-type armor) - the pre-press
     * checks are relaxed accordingly and a no-op swap (completely full
     * inventory) is diagnosed precisely.
     */
    private final boolean occupiedSwap;
    /** True while the flow guards its screens (config guardInput). */
    private final boolean guard;

    private final long startedAt = System.nanoTime();
    private boolean armorMoved;
    /** v4.3.0: the staging slot's stack was relocated to the fallback slot. */
    private boolean relocated;
    private String failReason;
    /**
     * Set when a number-key swap landed on the wrong slot (the player's
     * cursor moved between the verified hover and the key press): the note
     * tells the player exactly how to put the item back by hand.
     */
    private String misfireNote;

    /**
     * Production constructor: the real client port, the real helper link and
     * the guardInput setting from the config.
     */
    public NativeFlow(RepairBrain brain, int armorIndex, int hotbarE, int fallbackSlot,
                      RepairBrain.ItemView displacedView, int originalHeld,
                      RepairBrain.ItemView armorView, Listener listener) {
        this(brain, McPort.INSTANCE, BridgeLink.INSTANCE, armorIndex, hotbarE, fallbackSlot,
                displacedView, originalHeld, armorView, listener, ArmorRepairConfig.guardInput);
    }

    /** Full constructor - the headless test injects its simulator here. */
    NativeFlow(RepairBrain brain, GamePort port, HelperLink link, int armorIndex, int hotbarE,
               int fallbackSlot, RepairBrain.ItemView displacedView, int originalHeld,
               RepairBrain.ItemView armorView, Listener listener, boolean guard) {
        this.brain = brain;
        this.port = port;
        this.link = link;
        this.armorIndex = armorIndex;
        this.hotbarE = hotbarE;
        this.fallbackSlot = fallbackSlot;
        this.displacedView = displacedView;
        this.originalHeld = originalHeld;
        this.armorItemId = armorView != null && armorView.isPresent() ? armorView.id : -1;
        this.listener = listener;
        this.guard = guard;
        // v4.3.1: an occupied staging slot with no fallback slot = the armor
        // is swapped directly with the occupier (derived, no new parameter -
        // the brain already encodes the plan in fallbackSlot/displacedView)
        this.occupiedSwap = fallbackSlot < 0 && displacedView != null;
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
        } catch (HelperLink.Failure he) {
            log("warn", "helper failed mid-flow: " + he.getMessage()
                    + " - restarting it for the rollback");
            String err = link.ensureAlive();
            if (err != null && err.contains("throttled")) {
                // the 3 s restart throttle can block the rollback restart
                // when the flow itself just started the helper - wait out the
                // window and retry once instead of demanding manual action
                sleepQuiet(3200);
                err = link.ensureAlive();
            }
            if (err != null) {
                result = catastrophic("helper exe is unavailable (" + err + ") and the "
                        + pieceName() + " is still off - re-equip it manually");
            } else {
                result = rollback(new Abort(he.getMessage()));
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
     * and any screen the flow has open closed - through the exe (the
     * mod-side emergency close only runs when the helper is dead).
     */
    private void cleanupQuietly() {
        InputGuard.end();
        try {
            link.restoreCursor();
        } catch (Throwable ignored) {
            // best effort - the helper may already be gone
        }
        try {
            closeFlowScreen();
        } catch (Throwable ignored) {
            // best effort
        }
    }

    private RepairBrain.NativeResult execute() throws Abort, HelperLink.Failure {

        // ---- prepare ------------------------------------------------------
        requirePlayer();
        String err = link.ensureAlive();
        if (err != null) throw new Abort("helper unavailable: " + err);

        // the staging slot's key must be a keyboard key the exe can post
        int hotVk = port.hotbarKeyVk(hotbarE);
        int hotLwjgl = port.hotbarKeyLwjgl(hotbarE);
        if (hotVk < 0 || hotLwjgl < 0) throw new Abort("hotbar slot " + (hotbarE + 1)
                + " is bound to a mouse button - cannot select it with the helper");

        // v4.3.0: the fallback slot's key too, when the staging slot was occupied
        int fbVk = -1, fbLwjgl = -1;
        if (fallbackSlot >= 0 && displacedView != null) {
            fbVk = port.hotbarKeyVk(fallbackSlot);
            fbLwjgl = port.hotbarKeyLwjgl(fallbackSlot);
            if (fbVk < 0 || fbLwjgl < 0) throw new Abort("hotbar slot " + (fallbackSlot + 1)
                    + " (the fallback for the stack in slot " + (hotbarE + 1)
                    + ") is bound to a mouse button - cannot relocate with the helper");
        }

        // wait until the player has no screen open (they may just have closed chat)
        waitFor("no screen open", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return port.screenKind() == GamePort.SCREEN_NONE;
            }
        });

        if (guard) InputGuard.begin();
        link.saveCursor(); // the player's cursor is put back at the end

        log("info", "EXE flow: " + pieceName() + " -> hotbar " + hotbarE
                + (fallbackSlot >= 0 ? " (slot " + (hotbarE + 1) + " first moves to slot "
                    + (fallbackSlot + 1) + ")" : "")
                + " (verified hover + digit swap, cursor is restored afterwards)");

        // ---- phase A0: relocate the staging slot's stack (hotbar<->hotbar) -
        if (fallbackSlot >= 0 && displacedView != null) {
            relocateHotbarItem(hotbarE, fallbackSlot, displacedView, fbVk, fbLwjgl);
            relocated = true;
        }

        // ---- phase A: armor -> hotbar (inventory, verified hover, digit) --
        swapWithArmorSlot(false, hotVk, hotLwjgl);

        // ---- phase B: select the piece as the held item - the HOLD --------
        if (heldNow() != hotbarE) {
            link.key(hotVk); // no screen open: vanilla hotbar select + C09
            final int expect = hotbarE;
            waitFor("armor held", ACTION_WAIT_MS, new Condition() {
                public boolean holds() {
                    return heldNow() == expect;
                }
            });
        }

        // ---- phase C: WATCH for the repair (v4.3.0) -----------------------
        // No keys are pressed here in MANUAL mode: the player's macro key
        // (default TAB) sends the repair and the synced durability shows it.
        // When the damage drops, the piece is swapped back; when the wait
        // times out, the config decides between re-equipping UNREPAIRED
        // (with a clear warning) and the v4.2.2 hold-only end.
        //
        // v4.4.0 SEMI/FULL modes: the flow sends the repair command ITSELF -
        // twice, with a short gap (the second send catches the ghost-item
        // race where the first command repairs nothing). v4.4.1: every send
        // is VERIFIED (the MacroSend marker) and carries the direct-mirror
        // fallback, so a swallowed macro key press costs ~450 ms instead of
        // the whole watch - see sendRepairCommand.
        RepairBrain.Settings cfg = brain.getSettings();
        boolean watch = cfg.autoWearBack && !brain.isTestRunning();
        int startDamage = -1;
        boolean repaired = false;
        boolean playerReequipped = false;
        if (watch) {
            RepairBrain.ItemView held = port.hotbarView(hotbarE);
            startDamage = held.isPresent() ? held.damage : 0;
            if (cfg.autoSend) {
                log("info", "EXE flow SEND: repair command (1/2): " + cfg.command);
                sendRepairCommand(cfg.command);
                boolean pieceLeft = false;
                long gapDeadline = System.currentTimeMillis() + SEND_GAP_MS;
                while (System.currentTimeMillis() < gapDeadline) {
                    checkCancelled();
                    requirePlayer();
                    RepairBrain.ItemView stage = port.hotbarView(hotbarE);
                    if (!stage.isPresent() || stage.id != armorItemId) {
                        pieceLeft = true; // the player acted - the watch below ends it
                        break;
                    }
                    if (stage.maxDamage > 0 && stage.damage < startDamage) {
                        repaired = true;
                        break;
                    }
                    sleep(POLL_MS);
                }
                if (repaired) {
                    log("info", "EXE flow SEND: the repair landed after the first send"
                            + " (damage " + startDamage + " -> "
                            + port.hotbarView(hotbarE).damage + ") - no second send");
                } else if (!pieceLeft) {
                    log("info", "EXE flow SEND: repair command (2/2): " + cfg.command);
                    sendRepairCommand(cfg.command);
                }
            }
            long deadline = System.currentTimeMillis() + cfg.repairWaitTicks * 50L;
            log("info", "EXE flow WATCH: waiting up to " + (cfg.repairWaitTicks / 20.0)
                    + "s for the " + pieceName() + " to be repaired"
                    + (cfg.autoSend ? " (the flow sent the command; a manual macro press"
                        + " or chat works too)" : " (macro key or chat)")
                    + "; damage " + startDamage + "/" + held.maxDamage);
            while (true) {
                checkCancelled();
                requirePlayer();
                RepairBrain.ItemView stage = port.hotbarView(hotbarE);
                if (!stage.isPresent() || stage.id != armorItemId) {
                    if (port.armorView(armorIndex).isPresent()
                            && port.armorView(armorIndex).id == armorItemId) {
                        playerReequipped = true;
                    }
                    break; // the piece left the staging slot - the player acted
                }
                if (stage.maxDamage > 0 && stage.damage < startDamage) {
                    repaired = true;
                    break;
                }
                if (System.currentTimeMillis() > deadline) {
                    break; // timeout - the config decides below
                }
                sleep(POLL_MS);
            }
        }

        if (playerReequipped) {
            String note = pieceName() + " is back on your body (you re-equipped it yourself)";
            log("info", "EXE flow DONE: " + note);
            return result(true, null, note, false, true);
        }
        if (watch && !repaired && !armorInStage()) {
            String note = "WARN: the " + pieceName() + " left hotbar slot " + (hotbarE + 1)
                    + " - check your inventory";
            log("warn", "EXE flow: " + note);
            return new RepairBrain.NativeResult(true, null, note, true);
        }

        if (watch && !repaired && !cfg.wearBackOnTimeout) {
            // the v4.2.2 contract: the hold is the end, the player decides
            String note = pieceName() + " is HELD in your hand (hotbar slot "
                    + (hotbarE + 1) + ") - repair it now (macro key or chat) and re-equip it"
                    + " when you are done";
            log("info", "EXE flow DONE (no repair within the wait, wearBackOnTimeout=false): "
                    + note);
            return result(true, null, note);
        }

        // ---- phase D: WEAR-BACK (v4.3.0) ----------------------------------
        // also runs when the watch is off for TEST flows? no - tests end at
        // the hold (watch=false above skips phase D via the hold note)
        if (watch) {
            swapWithArmorSlot(true, hotVk, hotLwjgl);
            if (relocated && displacedView != null) {
                relocateHotbarItem(fallbackSlot, hotbarE, displacedView, hotVk, hotLwjgl);
                relocated = false;
            }
            // restore the previously held slot
            if (originalHeld >= 0 && originalHeld != hotbarE && heldNow() != originalHeld) {
                int vk = port.hotbarKeyVk(originalHeld);
                if (vk >= 0) link.key(vk);
            }
            RepairBrain.ItemView worn = port.armorView(armorIndex);
            int pctLeft = worn.isPresent() && worn.maxDamage > 0
                    ? (worn.maxDamage - worn.damage) * 100 / worn.maxDamage : 0;
            if (repaired) {
                String note = pieceName() + " repaired (" + pctLeft + "% left) - back on your body";
                log("info", "EXE flow DONE: " + note);
                // worn=true: waitArmorBackOnBody VERIFIED the piece on the
                // body and the staging slot empty (attempted vs confirmed)
                return result(true, null, note, false, true);
            }
            String note = "WARN: no repair detected - " + pieceName() + " re-equipped UNREPAIRED ("
                    + pctLeft + "% left) - press the repair key to try again";
            log("warn", "EXE flow DONE: " + note);
            return result(true, null, note, true, true);
        }

        // v4.2.2 hold-only end (tests and autoWearBack=false)
        String note = pieceName() + " is HELD in your hand (hotbar slot "
                + (hotbarE + 1) + ") - repair it now (macro key or chat) and re-equip it when you are done";

        log("info", "EXE flow DONE: " + note);
        return result(true, null, note);
    }

    // ------------------------------------------------------- verified swap

    /** Digit-press phases: what the pre-press check must guarantee. */
    private static final int PHASE_UNEQUIP = 0;  // armor -> empty staging slot
    private static final int PHASE_RESTORE = 1;  // staging slot -> empty armor slot
    private static final int PHASE_RELOCATE = 2; // hotbar <-> hotbar (both known)

    /**
     * One verified swap between the armor slot and the staging hotbar slot:
     * open the inventory with a real key press through the exe, aim the
     * cursor at the armor slot, VERIFY the hover, press the digit, wait for
     * the swap to land (with a precise diagnosis - and a misfire note - when
     * it does not), close the screen with a real key press.
     *
     * @param restore true for the armor-back phase (hotbar -> armor slot)
     */
    private void swapWithArmorSlot(boolean restore, int hotVk, int hotLwjgl)
            throws Abort, HelperLink.Failure {
        final String tag = restore ? " (restore)" : "";
        openOwnInventory();
        waitFor("inventory screen" + tag, SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return port.screenKind() == GamePort.SCREEN_INVENTORY;
            }
        });

        // the slot content must still be what the flow expects before aiming
        if (restore) {
            if (!armorInStage()) {
                throw new Abort("the " + pieceName() + " left hotbar " + (hotbarE + 1)
                        + " before the restore - move it back by hand");
            }
        } else {
            if (!armorSlotOccupied()) {
                throw new Abort("the " + pieceName() + " is no longer equipped");
            }
        }

        int containerSlot = 5 + armorIndex;
        pressVerifiedDigit(containerSlot, hotbarE, hotVk, hotLwjgl,
                restore ? PHASE_RESTORE : PHASE_UNEQUIP, null);

        if (!restore) {
            waitArmorMovedToStage();
            armorMoved = true;
        } else {
            waitArmorBackOnBody(containerSlot, hotbarE, hotVk, hotLwjgl);
            armorMoved = false;
        }

        closeOwnInventory();
        waitFor("inventory closed" + tag, SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return port.screenKind() == GamePort.SCREEN_NONE;
            }
        });
    }

    /**
     * v4.3.0: move one known stack between two KNOWN hotbar slots with a
     * verified hover + digit swap (hotbar<->hotbar mode-2 is a pure two-way
     * exchange - the vanilla relocation jump can never happen). Used to move
     * the staging slot's occupier out of the way before the armor swap and
     * back into place after the wear-back.
     *
     * @param fromIdx the hotbar slot that currently holds the stack
     * @param toIdx   the hotbar slot to move it into (must be empty)
     * @param toVk    the DIGIT of the destination slot (mode 2 swaps the
     *                hovered slot with the digit's slot)
     */
    private void relocateHotbarItem(int fromIdx, int toIdx, RepairBrain.ItemView expected,
                                    int toVk, int toLwjgl)
            throws Abort, HelperLink.Failure {
        RepairBrain.ItemView current = port.hotbarView(fromIdx);
        if (!current.isPresent() || (expected != null && current.id != expected.id)) {
            // nothing to do (the stack moved on its own before the flow got here)
            log("info", "relocate: hotbar " + (fromIdx + 1) + " no longer holds the expected"
                    + " stack (" + current + ") - nothing to move");
            return;
        }
        if (port.hotbarView(toIdx).isPresent()) {
            throw new Abort("hotbar slot " + (toIdx + 1) + " (the relocation target) is no "
                    + "longer empty (picked something up?) - nothing was pressed, nothing was moved");
        }
        openOwnInventory();
        waitFor("inventory screen (relocate)", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return port.screenKind() == GamePort.SCREEN_INVENTORY;
            }
        });
        if (!port.hotbarView(fromIdx).isPresent()) {
            closeOwnInventory();
            log("info", "relocate: the stack left hotbar " + (fromIdx + 1)
                    + " before the click - nothing to move");
            return;
        }
        pressVerifiedDigit(36 + fromIdx, toIdx, toVk, toLwjgl, PHASE_RELOCATE, expected);
        // wait for the stack to land in the destination slot
        long deadline = System.currentTimeMillis() + ACTION_WAIT_MS;
        while (true) {
            checkCancelled();
            requirePlayer();
            RepairBrain.ItemView dest = port.hotbarView(toIdx);
            if (dest.isPresent() && (expected == null || dest.id == expected.id)
                    && !port.hotbarView(fromIdx).isPresent()) {
                log("info", "relocate confirmed: the stack is now in hotbar " + (toIdx + 1)
                        + ", hotbar " + (fromIdx + 1) + " is free");
                break;
            }
            if (System.currentTimeMillis() > deadline) {
                closeOwnInventory();
                RepairBrain.ItemView from = port.hotbarView(fromIdx);
                if (from.isPresent() && (expected == null || from.id == expected.id)
                        && !port.hotbarView(toIdx).isPresent()) {
                    throw new Abort("the relocation swap was not applied by the server (the "
                            + "stack is still in hotbar " + (fromIdx + 1) + ")");
                }
                RepairBrain.ItemView stagedNow = port.hotbarView(toIdx);
                if (stagedNow.isPresent() && (expected == null || stagedNow.id != expected.id)) {
                    misfireNote = "MANUAL: the relocation digit hit the slot under your cursor - "
                            + "hotbar " + (toIdx + 1) + " now holds a " + stagedNow.id
                            + " (item " + stagedNow.count + "). Open the inventory and put it "
                            + "back by hand (the stack from hotbar " + (fromIdx + 1)
                            + " may have moved too).";
                    throw new Abort("the relocation digit hit a different slot");
                }
                throw new Abort("the relocation swap did not land (from hotbar " + (fromIdx + 1)
                        + " to " + (toIdx + 1) + ")");
            }
            sleep(POLL_MS);
        }
        closeOwnInventory();
        waitFor("inventory closed (relocate)", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return port.screenKind() == GamePort.SCREEN_NONE;
            }
        });
    }

    /**
     * THE click-safety-critical method: aim the cursor at the armor slot and
     * press the staging slot's digit key - but ONLY after the game itself
     * confirms the armor slot as the hovered one AND the exchange is still a
     * pure two-way swap. The digit swaps THE HOVERED SLOT; an unverified
     * hover is a hard abort with nothing pressed (the 3.0.0 postmortem: the
     * old "continuing carefully" fallback is what dumped inventory items
     * into the hotbar).
     */
    private void pressVerifiedDigit(int containerSlot, int digitSlot, int digitVk,
                                    int digitLwjgl, int phase,
                                    RepairBrain.ItemView expectedStack)
            throws Abort, HelperLink.Failure {
        long deadline = System.currentTimeMillis() + HOVER_VERIFY_MS;
        int hoverRefusals = 0;
        String lastRefusal = null;
        while (true) {
            // fresh geometry on every attempt: the window may move or be
            // resized between attempts (the live 3.0.0 log showed exactly
            // that, one slot-sized drift per attempt)
            int[] target = hoverTarget(containerSlot);
            long aimAt = System.currentTimeMillis();
            int[] arrived;
            try {
                arrived = link.hover(target[0], target[1]);
            } catch (HelperLink.Failure he) {
                // v4.2.1: a refused MHOVER is not automatically a dead
                // helper. The live 4.2.0-17 run answered "ERR MOVE <target>
                // <cursor>" when the cursor was still parked at its
                // pre-move position (or where the player's own hand had
                // just moved it) - a transient the settle window usually
                // absorbs, and one that must never kill a rollback (it
                // produced two CATASTROPHICs in the live run). Re-aim and
                // re-hover within the deadline; only a persistent refusal
                // (or a dead helper - the next command throws too) aborts.
                hoverRefusals++;
                lastRefusal = he.getMessage();
                if (hoverRefusals == 1) {
                    log("warn", "the helper refused the hover (" + he.getMessage()
                            + ") - re-aiming and retrying");
                }
                sleep(20);
                if (System.currentTimeMillis() > deadline) {
                    throw new Abort("the helper refused the hover "
                            + hoverRefusals + " time(s) (last: " + lastRefusal
                            + ") - nothing was pressed, nothing was moved");
                }
                continue;
            }
            diag("aim slot=" + containerSlot
                    + " targetScreen=" + target[0] + "," + target[1]
                    + " cursorReadback=" + arrived[0] + "," + arrived[1]
                    + " cursorPhysical=" + arrived[2] + "," + arrived[3]
                    + (phase == PHASE_RESTORE ? " phase=restore"
                        : phase == PHASE_RELOCATE ? " phase=relocate" : " phase=unequip"));
            diagChain(port.coordDiagnostics(containerSlot));
            try {
                long attemptDeadline = System.currentTimeMillis() + 200;
                while (System.currentTimeMillis() < attemptDeadline) {
                    checkCancelled();
                    int hovered = port.hoveredContainerSlot();
                    if (hovered == containerSlot) {
                        diag("verify slot=" + containerSlot
                                + " hovered=" + hovered + " settledMs="
                                + (System.currentTimeMillis() - aimAt) + " result=PASS");
                        // THE INVARIABLE RULE, re-checked at press time: the
                        // world can change between the flow's snapshot and
                        // this key press (walking over a drop fills an
                        // inventory slot instantly). Vanilla mode-2 with a
                        // non-empty staging slot relocates the displaced item
                        // through getFirstEmptyStack (the "sword jump"), and
                        // a filled armor slot would be displaced the same way
                        // - so the digit is pressed ONLY when both sides of
                        // the exchange are exactly as planned. The abort
                        // leaves everything untouched. (v4.3.1: the occupied
                        // staging swap EXPECTS the digit slot to hold the
                        // displaced stack - only a different stack aborts.)
                        if (phase == PHASE_UNEQUIP && port.hotbarView(digitSlot).isPresent()) {
                            RepairBrain.ItemView now = port.hotbarView(digitSlot);
                            if (!occupiedSwap || displacedView == null
                                    || now.id != displacedView.id) {
                                throw new Abort("hotbar slot " + (digitSlot + 1)
                                        + " is no longer the expected staging state (picked "
                                        + "something up?) - nothing was pressed, nothing was moved");
                            }
                        }
                        if (phase == PHASE_RESTORE && port.armorView(armorIndex).isPresent()) {
                            RepairBrain.ItemView body = port.armorView(armorIndex);
                            // v4.3.1: a same-type piece on the body (a spare
                            // the occupied swap put there) pure-swaps cleanly
                            // with the held piece (vanilla mode-2: both sides
                            // accept each other's stacks); a FOREIGN occupant
                            // is still a hard stop
                            if (body.id != armorItemId) {
                                throw new Abort("the " + pieceName() + "'s armor slot is "
                                        + "occupied by something else - nothing was pressed, "
                                        + "nothing was moved");
                            }
                        }
                        if (phase == PHASE_RELOCATE) {
                            if (port.hotbarView(digitSlot).isPresent()) {
                                throw new Abort("hotbar slot " + (digitSlot + 1)
                                        + " (the relocation target) is no longer empty - "
                                        + "nothing was pressed, nothing was moved");
                            }
                            RepairBrain.ItemView from = port.hotbarView(containerSlot - 36);
                            if (!from.isPresent() || (expectedStack != null
                                    && from.id != expectedStack.id)) {
                                throw new Abort("the stack to relocate is no longer in hotbar "
                                        + (containerSlot - 36 + 1) + " - nothing was pressed, "
                                        + "nothing was moved");
                            }
                        }
                        // verified - announce the key to the guard and post it
                        if (guard) InputGuard.expectKey(digitLwjgl);
                        link.key(digitVk);
                        log("debug", "hover verified, digit " + (digitSlot + 1)
                                + (phase == PHASE_RESTORE ? " pressed (restore)"
                                    : phase == PHASE_RELOCATE ? " pressed (relocate)"
                                    : " pressed"));
                        return;
                    }
                    Thread.sleep(POLL_MS);
                }
            } catch (InterruptedException e) {
                throw new Abort("interrupted while verifying the hover");
            }
            if (System.currentTimeMillis() > deadline) {
                int hovered = port.hoveredContainerSlot();
                diag("verify slot=" + containerSlot + " hovered=" + hovered
                        + " settledMs=" + (System.currentTimeMillis() - aimAt)
                        + " result=FAIL (the game shows "
                        + (hovered >= 0 ? "slot " + hovered : "no slot")
                        + " as hovered)"
                        + (hoverRefusals > 0 ? " [" + hoverRefusals + " hover refusal(s), last: "
                            + lastRefusal + "]" : ""));
                throw new Abort("could not aim the cursor at "
                        + (phase == PHASE_RELOCATE
                            ? "hotbar slot " + (containerSlot - 36 + 1)
                            : "the " + pieceName() + " slot")
                        + " (the game shows " + (hovered >= 0
                                ? "slot " + hovered : "no slot")
                        + " as hovered)"
                        + (hoverRefusals > 0 ? " - the helper refused " + hoverRefusals
                            + " hover(s) (last: " + lastRefusal + ")" : "")
                        + " - nothing was pressed, nothing was moved");
            }
        }
    }

    /**
     * The [AR-DIAG] aim/verify record - the authoritative per-attempt
     * coordinate trace. INFO while a /armorrepair test or diagnose flow
     * runs (and for every verify FAILURE, which is exactly when the
     * geometry is needed); debug level otherwise, so normal successful
     * gameplay keeps the console clean while the trace stays retrievable.
     */
    private void diag(String message) {
        boolean loud = brain.isTestRunning()
                || message.startsWith("verify") && message.contains("result=FAIL");
        log(loud ? "info" : "debug", "[AR-DIAG] " + message);
    }

    /** One compact [AR-DIAG] line carrying the Minecraft-side snapshot. */
    private void diagChain(String[] snapshot) {
        if (snapshot == null) {
            diag("chain snapshot unavailable (the inventory screen closed?)");
            return;
        }
        StringBuilder sb = new StringBuilder("chain ");
        for (String kv : snapshot) {
            if (sb.length() > 6) sb.append(' ');
            sb.append(kv);
        }
        diag(sb.toString());
    }

    /**
     * Screen-space target for a container slot, anchored to the LIVE slot
     * position of the open inventory (see McPort.slotGuiPoint for why the
     * container's own guiLeft/guiTop fields are read instead of re-deriving
     * them - the potion-effect shift). Converted to SCREEN pixels with the
     * window rect from the helper (hover takes screen coordinates for its
     * SendInput move).
     */
    private int[] hoverTarget(int containerSlot) throws Abort, HelperLink.Failure {
        int[] rect = link.winRect();
        if (rect[4] == 1) throw new Abort("the Minecraft window is minimized - deferring");
        int[] guiPoint = port.slotGuiPoint(containerSlot);
        if (guiPoint == null) throw new Abort("the inventory screen closed before the hover");
        return computeHoverTarget(containerSlot, rect, guiPoint);
    }

    /**
     * THE coordinate pipeline, shared by the repair flow and the diagnose
     * flow (one source of truth): client-rect origin + GUI point scaled by
     * real-client-pixels-per-GUI-pixel, verified to land inside the very
     * client rect it was computed from. rect = {x, y, w, h, mini, vx, vy,
     * vw, vh} from the helper; guiPoint = {guiX, guiY, guiW, guiH} from the
     * live screen.
     */
    static int[] computeHoverTarget(int containerSlot, int[] rect, int[] guiPoint)
            throws Abort {
        float px = rect[2] / (float) guiPoint[2];  // real client pixels per GUI pixel
        float py = rect[3] / (float) guiPoint[3];
        int[] target = new int[]{
                rect[0] + Math.round(guiPoint[0] * px),
                rect[1] + Math.round(guiPoint[1] * py)};
        // THE INVARIABLE RULE, aim-time edition: the target must land inside
        // the very client rect it was computed from. For any sane geometry
        // this holds by construction (guiX scales into [0, client width]),
        // so a violation means the rect or the GUI point is corrupt - the
        // live 4.1.0 run produced exactly that - and the numbers are
        // refused here, never sent to the helper. The full geometry goes
        // into the message so the next live run diagnoses itself.
        if (target[0] < rect[0] || target[0] >= rect[0] + rect[2]
                || target[1] < rect[1] || target[1] >= rect[1] + rect[3]) {
            throw new Abort("computed a hover target outside the Minecraft window (armor slot "
                    + containerSlot + "): target " + target[0] + "," + target[1]
                    + " from client rect " + rect[0] + "," + rect[1] + " " + rect[2] + "x"
                    + rect[3] + ", GUI point " + guiPoint[0] + "," + guiPoint[1] + " of "
                    + guiPoint[2] + "x" + guiPoint[3] + " - deferring");
        }
        return target;
    }

    /**
     * Wait for the armor to land in the staging slot after the digit press -
     * and on timeout DIAGNOSE the state instead of reporting a bare timeout:
     * a foreign item in the staging slot means the swap hit the slot under
     * the player's cursor (they moved mid-press); a still-equipped piece
     * means the server refused the swap. Both are safe, both get a precise
     * message.
     */
    private void waitArmorMovedToStage() throws Abort {
        long deadline = System.currentTimeMillis() + ACTION_WAIT_MS;
        while (true) {
            checkCancelled();
            requirePlayer();
            if (armorInStage()) return;
            if (System.currentTimeMillis() > deadline) break;
            sleep(POLL_MS);
        }
        RepairBrain.ItemView stage = port.hotbarView(hotbarE);
        if (stage.isPresent()) {
            // v4.3.1: the occupied staging swap with a COMPLETELY full
            // inventory is a vanilla clean no-op - the occupier cannot be
            // displaced, so the armor never left the body. Diagnose it as
            // what it is (nothing was moved) instead of a cursor misfire.
            if (occupiedSwap && displacedView != null && stage.id == displacedView.id
                    && armorSlotOccupied()) {
                throw new Abort("the inventory has no free slot for the stack in hotbar "
                        + (hotbarE + 1) + " - the server could not displace it, nothing "
                        + "was moved (free one inventory slot and try again)");
            }
            misfireNote = "MANUAL: the swap hit the slot under your cursor - hotbar "
                    + (hotbarE + 1) + " now holds a " + stage.id + " (item " + stage.count
                    + ", damage " + stage.damage + "). Open the inventory, hover the empty slot "
                    + "the item came from and press " + (hotbarE + 1) + " to put it back (the "
                    + pieceName() + " is still equipped).";
            throw new Abort("the number-key swap hit a different slot");
        }
        if (armorSlotOccupied()) {
            throw new Abort("the server did not apply the swap (the " + pieceName()
                    + " is still equipped and hotbar " + (hotbarE + 1) + " is empty)");
        }
        throw new Abort("the " + pieceName() + " is neither equipped nor in hotbar "
                + (hotbarE + 1) + " - the server moved it somewhere else?");
    }

    /**
     * Wait for the armor to be back on the body; the digit is re-aimed and
     * re-pressed once when it goes missing in action before the flow gives up.
     * v4.3.1: the success condition is the DESTINATION side only - the body
     * holds a piece of the repaired item's id. (The old "and the staging slot
     * emptied" half cannot distinguish the piece from a same-id spare that
     * the occupied swap exchanged it with; a rejected swap still shows the
     * body empty and is caught by the retry below.)
     */
    private void waitArmorBackOnBody(int containerSlot, int digitSlot, int hotVk, int hotLwjgl)
            throws Abort, HelperLink.Failure {
        long deadline = System.currentTimeMillis() + ACTION_WAIT_MS;
        while (true) {
            checkCancelled();
            requirePlayer();
            if (armorSlotOccupied()) return;
            if (System.currentTimeMillis() > deadline) break;
            sleep(POLL_MS);
        }
        if (armorInStage() && !armorSlotOccupied()
                && port.screenKind() == GamePort.SCREEN_INVENTORY) {
            log("warn", "the restore digit did not land - aiming and pressing it once more");
            pressVerifiedDigit(containerSlot, digitSlot, hotVk, hotLwjgl, PHASE_RESTORE, null);
            waitFor("armor back in its slot (retry)", ACTION_WAIT_MS, new Condition() {
                public boolean holds() {
                    return armorSlotOccupied();
                }
            });
            return;
        }
        throw new Abort("the " + pieceName() + " did not return to its armor slot");
    }

    // ------------------------------------------------------ screens + chat

    /**
     * Open the player's own inventory with the REAL inventory key press
     * through the helper exe - the mod never opens screens itself. The
     * vanilla runTick E-key path runs unmodified: C16
     * OPEN_INVENTORY_ACHIEVEMENT goes out and displayGuiScreen(new
     * GuiInventory) fires GuiOpenEvent, where the handler swaps in the
     * GuardedInventory while a flow is active.
     */
    private void openOwnInventory() throws Abort, HelperLink.Failure {
        final int vk = port.inventoryKeyVk();
        if (vk < 0) {
            throw new Abort("the inventory key is bound to a mouse button or unmappable -"
                    + " rebind it to a keyboard key (Options > Controls)");
        }
        waitScreenClear("before opening the inventory");
        link.key(vk);
        log("debug", "inventory key posted through the helper (vanilla E-key open path)");
    }

    /**
     * Close it with the real inventory key press: the vanilla
     * GuiContainer.keyTyped close path (EntityPlayerSP.closeScreen -> C0D
     * CloseWindow). The guarded screen always lets the inventory key
     * through - it is the player's panic button too.
     */
    private void closeOwnInventory() throws Abort, HelperLink.Failure {
        final int vk = port.inventoryKeyVk();
        if (vk < 0) {
            throw new Abort("the inventory key became unmappable mid-flow");
        }
        link.key(vk);
        log("debug", "inventory key posted through the helper (vanilla close path)");
    }

    /**
     * ONE verified repair-command send (v4.4.1, semi/full modes): tap the
     * repair-macro key through the exe and wait for the tick drain to
     * record the EXACT command in {@link MacroSend} - the same packet-level
     * confirmation the v4.2.0 macro step ran (a corrupted or missing send
     * is never mistaken for a success).
     *
     * When the verification window closes with no matching send, the
     * v4.2.1 direct-mirror fallback carries the send: the port sends the
     * identical chat-Enter packet on the client thread, re-checking
     * arrivedAfter first and opening the drain suppression window (a
     * late-ticking press cannot double-send; this method never clears a
     * window opened by an EARLIER send of the same flow - a straggler press
     * from the first send must stay protected). A send that was recorded
     * but does not match the expected command (a mid-flow config reload, a
     * foreign send) is NEVER confirmed and NEVER piled on - the flow aborts
     * with the drain's diagnostics.
     *
     * A macro key the helper cannot press (mouse-bound, unmappable) sends
     * directly through the same mirror: the old v4.4.0 path logged a
     * warning and then watched a repair only the player could make - three
     * dead seconds ending in "UNREPAIRED" - while the identical packet is
     * one client-thread call away.
     */
    private void sendRepairCommand(String command) throws Abort, HelperLink.Failure {
        final int vk = port.macroKeyVk();
        if (vk > 0) {
            waitScreenClear("before the macro key press");
            // v4.2.1: clear a STALE suppression window only here, at the
            // flow's first send - later sends of this flow must never
            // reopen the drain window over a straggler press from an
            // earlier fallback of the SAME flow.
            MacroSend.clearSuppression();
            final long fromMs = System.currentTimeMillis();
            link.key(vk);
            long deadline = System.currentTimeMillis() + MACRO_VERIFY_MS;
            while (true) {
                checkCancelled();
                requirePlayer();
                if (MacroSend.arrivedAfter(fromMs, command)) break;
                if (System.currentTimeMillis() > deadline) {
                    String foreign = MacroSend.sendSince(fromMs);
                    if (foreign != null && !foreign.equals(command)) {
                        throw new Abort("the macro key press did not send \"" + command
                                + "\" - it sent \"" + foreign + "\" instead (the command"
                                + " changed under the flow?) - nothing was confirmed - "
                                + MacroSend.describeWindow(fromMs));
                    }
                    if (port.directSendCommand(command, fromMs)) {
                        log("info", "the macro key press did not send the command ("
                                + MacroSend.lastSendMode() + " path) - it went out through"
                                + " the vanilla chat-Enter mirror directly (identical C01"
                                + " packet; " + MacroSend.describeWindow(fromMs) + ")");
                        break;
                    }
                    throw new Abort("the macro key press did not send \"" + command
                            + "\" and the direct send was refused - nothing was confirmed"
                            + " - " + MacroSend.describeWindow(fromMs));
                }
                sleep(POLL_MS);
            }
        } else {
            // fromMs = now: only a send recorded from HERE on counts - a
            // previous flow's send of the same command must never stand in
            // for this one (the directSendCommand arrivedAfter re-check)
            if (!port.directSendCommand(command, System.currentTimeMillis())) {
                throw new Abort("the repair macro key is bound to a mouse button and the"
                        + " direct chat-Enter send was refused - nothing was sent");
            }
            log("info", "the repair macro key cannot be pressed by the helper - the"
                    + " command went out through the vanilla chat-Enter mirror directly");
        }
        InputGuard.noteSentCommand(command);
        log("debug", "repair command sent (" + MacroSend.lastSendMode() + "): " + command);
    }

    /**
     * Close any screen the flow has open - through the exe with a real key
     * press (inventory key for inventory screens, ESC for chat); the
     * mod-side close only runs as a last-resort fallback when the helper is
     * dead (leaving a guarded screen up would be worse).
     *
     * @return true when no inventory/chat screen is left open afterwards
     */
    private boolean closeFlowScreen() {
        int kind = port.screenKind();
        if (kind != GamePort.SCREEN_INVENTORY && kind != GamePort.SCREEN_CHAT) {
            return true; // nothing of ours is open
        }
        boolean chat = kind == GamePort.SCREEN_CHAT;
        try {
            if (link.isAlive()) {
                int vk = chat ? 0x1B : port.inventoryKeyVk(); // ESC closes chat, E closes inventory
                if (vk > 0) {
                    link.key(vk);
                    long deadline = System.currentTimeMillis() + 500;
                    while (port.screenKind() != GamePort.SCREEN_NONE
                            && System.currentTimeMillis() < deadline) {
                        sleepQuiet(10);
                    }
                    if (port.screenKind() == GamePort.SCREEN_NONE) {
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
        boolean closed = port.emergencyCloseScreen();
        log("warn", "a screen was closed mod-side as an emergency (the helper exe"
                + " could not do it) - this is the only mod-side screen action");
        return closed;
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Wait until the player has no screen open (the exe's open-key presses
     * only open screens from the in-game state; a screen the player just
     * opened gets a brief moment to close first). A clean abort names the
     * blocking screen when it stays open.
     */
    private void waitScreenClear(String what) throws Abort {
        long deadline = System.currentTimeMillis() + 600;
        while (port.screenKind() != GamePort.SCREEN_NONE) {
            checkCancelled();
            requirePlayer();
            if (System.currentTimeMillis() > deadline) {
                throw new Abort("a screen is blocking the flow (" + what + "): "
                        + port.screenName() + " - close it first, then press the repair key"
                        + " again");
            }
            sleep(POLL_MS);
        }
    }

    // -------------------------------------------------------------- rollback

    private RepairBrain.NativeResult rollback(Abort a) {
        try {
            boolean playerOk = port.playerActive();
            if (!playerOk) {
                return catastrophic("the flow aborted (" + a.getMessage()
                        + ") and the player is dead/switched - check your hotbar slot "
                        + (hotbarE + 1) + " for the " + pieceName());
            }
            if (!armorMoved && armorSlotOccupied() && !relocated) {
                // the piece is on the body and the flow never moved it out
                // (or already restored it): nothing of ours is left to undo.
                // v4.3.1: the "staging slot must be free of the piece" half
                // of the old guard is gone - a same-id spare that the
                // occupied swap exchanged reads identically and would have
                // triggered a pointless second swap (piece back to staging)
                closeFlowScreen();
                if (misfireNote != null) {
                    log("warn", "EXE flow failed before the armor moved: " + a.getMessage());
                    return result(false, a.getMessage(), misfireNote);
                }
                log("warn", "EXE flow failed (" + a.getMessage()
                        + ") - the " + pieceName() + " is on the body, nothing left to undo");
                return result(false, a.getMessage(), "nothing was moved");
            }
            if (relocated && !armorInStage() && armorSlotOccupied()) {
                // only the staging slot's stack was relocated - put it back
                closeFlowScreen();
                String err = link.ensureAlive();
                if (err == null) {
                    int toVk = port.hotbarKeyVk(hotbarE);
                    if (toVk >= 0 && displacedView != null) {
                        relocateHotbarItem(fallbackSlot, hotbarE, displacedView, toVk,
                                port.hotbarKeyLwjgl(hotbarE));
                        relocated = false;
                        log("warn", "EXE flow rolled back (" + a.getMessage()
                                + ") - the staging slot's stack is back in slot "
                                + (hotbarE + 1));
                        return result(false, a.getMessage(), misfireNote != null
                                ? misfireNote : "rolled back, nothing lost");
                    }
                }
                return catastrophic(a.getMessage() + " - and the stack from hotbar slot "
                        + (hotbarE + 1) + " is still in hotbar slot " + (fallbackSlot + 1)
                        + "; move it back by hand");
            }
            if (!armorInStage()) {
                return catastrophic(a.getMessage() + " - and the " + pieceName()
                        + " is neither equipped nor in hotbar slot " + (hotbarE + 1)
                        + "; check your inventory");
            }

            // our own screen closes immediately; a screen the PLAYER opened
            // gets a moment to be closed by them
            int kind = port.screenKind();
            if (kind == GamePort.SCREEN_INVENTORY || kind == GamePort.SCREEN_CHAT) {
                closeFlowScreen();
            } else {
                long deadline = System.currentTimeMillis() + ROLLBACK_SCREEN_WAIT_MS;
                while (port.screenKind() != GamePort.SCREEN_NONE
                        && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50);
                    checkCancelled();
                }
                if (port.screenKind() != GamePort.SCREEN_NONE) {
                    return catastrophic(a.getMessage() + " - a GUI stayed open, so the rollback "
                            + "could not run; press E and move the " + pieceName()
                            + " from hotbar slot " + (hotbarE + 1) + " back onto your body");
                }
            }

            String err = link.ensureAlive();
            if (err != null) {
                return catastrophic("helper exe unavailable for the rollback (" + err
                        + "); press E and move the " + pieceName() + " from hotbar slot "
                        + (hotbarE + 1) + " back onto your body");
            }
            int hotVk = port.hotbarKeyVk(hotbarE);
            int hotLwjgl = port.hotbarKeyLwjgl(hotbarE);
            if (hotVk < 0 || hotLwjgl < 0) {
                return catastrophic("the hotbar keybinding changed mid-flow; press E and move "
                        + "the " + pieceName() + " from hotbar slot " + (hotbarE + 1)
                        + " back onto your body");
            }
            swapWithArmorSlot(true, hotVk, hotLwjgl);
            // v4.3.0: the staging slot's relocated stack goes back too
            if (relocated && displacedView != null) {
                try {
                    relocateHotbarItem(fallbackSlot, hotbarE, displacedView, hotVk, hotLwjgl);
                    relocated = false;
                } catch (Throwable rt) {
                    log("warn", "the staging slot's stack could not be returned: " + rt
                            + " - it is still in hotbar slot " + (fallbackSlot + 1));
                }
            }
            // restore the previously held slot
            if (originalHeld >= 0 && originalHeld != hotbarE && heldNow() != originalHeld) {
                int vk = port.hotbarKeyVk(originalHeld);
                if (vk >= 0) link.key(vk);
            }
            log("warn", "EXE flow rolled back (" + a.getMessage() + ") - " + pieceName()
                    + " re-equipped, inventory restored in " + elapsedMs() + " ms");
            return result(false, a.getMessage(), "rolled back, nothing lost");
        } catch (Throwable t) {
            return catastrophic("rollback failed (" + a.getMessage() + " / " + t
                    + ") - press E and move the " + pieceName() + " from hotbar slot "
                    + (hotbarE + 1) + " back onto your body");
        }
    }

    private RepairBrain.NativeResult catastrophic(String message) {
        log("error", "EXE flow CATASTROPHIC: " + message);
        return result(false, failReason != null ? failReason
                : "rollback incomplete", "MANUAL ACTION NEEDED: " + message);
    }

    // ------------------------------------------------------------- primitives

    private interface Condition {
        boolean holds();
    }

    /** Package-private so the diagnose flow can share the pipeline. */
    static final class Abort extends Exception {
        private static final long serialVersionUID = 1L;

        Abort(String message) {
            super(message);
        }
    }

    private void waitFor(String what, long timeoutMs, Condition cond) throws Abort {
        long deadline = System.currentTimeMillis() + timeoutMs;
        try {
            while (!cond.holds()) {
                checkCancelled();
                requirePlayer();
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

    // ------------------------------------------------------------ state reads

    private int heldNow() {
        return port.heldSlot();
    }

    private boolean armorInStage() {
        RepairBrain.ItemView v = port.hotbarView(hotbarE);
        return v.isPresent() && v.id == armorItemId;
    }

    private boolean armorSlotOccupied() {
        RepairBrain.ItemView v = port.armorView(armorIndex);
        return v.isPresent() && v.id == armorItemId;
    }

    // ---------------------------------------------------------------- helpers

    private void requirePlayer() throws Abort {
        if (!port.playerActive()) {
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

    private String elapsedMs() {
        return String.valueOf((System.nanoTime() - startedAt) / 1000000L);
    }

    private String pieceName() {
        return RepairBrain.PIECE_NAMES[armorIndex];
    }

    /** v4.2.2: three fields - no permission pass, no last reply, no durability flag. */
    private RepairBrain.NativeResult result(boolean success, String failReason, String note) {
        return new RepairBrain.NativeResult(success, failReason, note);
    }

    /** v4.3.1: the worn flag marks a VERIFIED re-equip (see NativeResult). */
    private RepairBrain.NativeResult result(boolean success, String failReason, String note,
                                            boolean warn, boolean worn) {
        return new RepairBrain.NativeResult(success, failReason, note, warn, worn);
    }

    private static void log(String level, String message) {
        String line = "[exe] " + message;
        if ("warn".equals(level)) LOG.warn(line);
        else if ("error".equals(level)) LOG.error(line);
        else if ("debug".equals(level)) LOG.debug(line);
        else LOG.info(line);
    }
}
