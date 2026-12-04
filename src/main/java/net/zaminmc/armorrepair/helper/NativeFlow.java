package net.zaminmc.armorrepair.helper;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import net.zaminmc.armorrepair.ArmorRepairConfig;
import net.zaminmc.armorrepair.RepairBrain;

/**
 * v4.1.0 EXE-mode repair flow - the pure engine. Runs on the background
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
 * The full sequence, all of it real input through the exe:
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
 *   6. digit key     -> vanilla hotbar select + C09 HeldItemChange
 *   7. macro key     -> v4.2.0: ONE real key press on the mod's repair-macro
 *                       keybind (default TAB); the handler's client-tick
 *                       drain sends the configured command exactly like a
 *                       chat Enter would (GuiScreen.sendChatMessage mirror,
 *                       C01 ChatMessage) - no chat screen is ever opened,
 *                       no text field exists, no WM_CHAR is typed; the send
 *                       is verified through the MacroSend marker
 *   8. repair confirmed by the server's chat reply or durability sync
 *   9. steps 1-5 again -> the piece is swapped back onto the armor slot
 *  10. final digit   -> selects the splash potion of healing (if one is in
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

    private static final Logger LOG = LogManager.getLogger("ArmorRepair");

    /** Chat lines the handler captured; polled for the repair confirmation. */
    public static final ConcurrentLinkedQueue<String> REPLY_QUEUE = new ConcurrentLinkedQueue<String>();

    private static final long SCREEN_WAIT_MS = 900;
    private static final long ACTION_WAIT_MS = 450;
    /** Total budget for aiming + verifying the hover before a hard abort. */
    private static final long HOVER_VERIFY_MS = 450;
    /** Budget for the macro key press to send the command (the handler's
     *  client-tick drain runs within a tick of the press). */
    private static final long MACRO_VERIFY_MS = 450;
    private static final long POLL_MS = 5;
    private static final long ROLLBACK_SCREEN_WAIT_MS = 3000;

    public interface Listener {
        /** Called exactly once when the flow ends (executor thread). */
        void onNativeFinished(RepairBrain.NativeResult result);
    }

    private final RepairBrain brain;
    private final RepairBrain.Settings cfg;
    private final GamePort port;
    private final HelperLink link;
    private final int armorIndex;      // 0=helmet..3=boots
    private final int hotbarE;         // empty hotbar slot used as the staging slot
    private final int originalHeld;    // hotbar index the player had selected
    private final int armorItemId;     // the item id of the piece being repaired
    /** v4.3.0 reserveHotbar: the staging slot's content just before the
     *  unequip digit is pressed - distinguishes "the server refused the swap
     *  (nothing changed anywhere)" from "the digit hit a different slot" in
     *  the reserved mode, where the staging slot is allowed to be occupied. */
    private RepairBrain.ItemView stageBeforePress;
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

    /**
     * Production constructor: the real client port, the real helper link and
     * the guardInput setting from the config.
     */
    public NativeFlow(RepairBrain brain, int armorIndex, int hotbarE, int originalHeld,
                      RepairBrain.ItemView armorView, Listener listener) {
        this(brain, McPort.INSTANCE, BridgeLink.INSTANCE, armorIndex, hotbarE, originalHeld,
                armorView, listener, ArmorRepairConfig.guardInput);
    }

    /** Full constructor - the headless test injects its simulator here. */
    NativeFlow(RepairBrain brain, GamePort port, HelperLink link, int armorIndex, int hotbarE,
               int originalHeld, RepairBrain.ItemView armorView, Listener listener,
               boolean guard) {
        this.brain = brain;
        this.cfg = brain.getSettings();
        this.port = port;
        this.link = link;
        this.armorIndex = armorIndex;
        this.hotbarE = hotbarE;
        this.originalHeld = originalHeld;
        this.armorItemId = armorView != null && armorView.isPresent() ? armorView.id : -1;
        this.listener = listener;
        this.guard = guard;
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

        int beforeDamage = currentDamage();

        // wait until the player has no screen open (they may just have closed chat)
        waitFor("no screen open", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return port.screenKind() == GamePort.SCREEN_NONE;
            }
        });

        if (guard) InputGuard.begin();
        link.saveCursor(); // the player's cursor is put back at the end

        log("info", "EXE flow: " + pieceName() + " -> "
                + (reserved()
                    ? "RESERVED hotbar " + (hotbarE + 1)
                        + (port.hotbarView(hotbarE).isPresent()
                            ? " (holds an item - vanilla moves it aside)" : " (empty)")
                    : "hotbar " + hotbarE)
                + " (verified hover + digit swap, cursor is restored afterwards)");

        // ---- phase A: armor -> hotbar (inventory, verified hover, digit) --
        swapWithArmorSlot(false, hotVk, hotLwjgl);

        // ---- phase B: select the piece, send the command (one macro press)
        // ---- phase C: wait for the server to confirm the repair -----------
        // v4.3.0 "Against The Odds": a failure HERE - and only here - holds
        // the piece instead of rolling back (the player repairs and re-equips
        // manually). Everything before the command stage still rolls back.
        commandStageActive = true;
        try {
            if (heldNow() != hotbarE) {
                link.key(hotVk); // no screen open: vanilla hotbar select + C09
                final int expect = hotbarE;
                waitFor("armor held", ACTION_WAIT_MS, new Condition() {
                    public boolean holds() {
                        return heldNow() == expect;
                    }
                });
            }
            macroRepairCommand();

            long timeoutMs = Math.max(20, cfg.repairTimeoutTicks) * 50L;
            long enterAt = System.currentTimeMillis();
            while (true) {
                checkCancelled();
                requirePlayer();
                pollReplies();
                if (failReason != null) throw new Abort(failReason);
                if (repairConfirmed(beforeDamage)) break;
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
        } catch (Abort a) {
            commandStageActive = false;
            if (shouldHold(a)) {
                return heldOnFailure(a);
            }
            throw a;
        }
        commandStageActive = false;
        int afterDamage = currentDamage();
        if (afterDamage < beforeDamage) sawDurabilityDrop = true;

        // ---- phase D: armor back onto the body ----------------------------
        swapWithArmorSlot(true, hotVk, hotLwjgl);

        // ---- phase E: select the splash healing potion (or previous slot) -
        int target = finalSlot();
        String targetNote;
        if (target >= 0 && heldNow() != target) {
            int vk = port.hotbarKeyVk(target);
            if (vk >= 0) {
                link.key(vk); // no screen open: vanilla hotbar select
                final int t = target;
                waitFor("final slot " + t + " selected", ACTION_WAIT_MS, new Condition() {
                    public boolean holds() {
                        return heldNow() == t;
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
            targetNote = target == heldNow() ? "selection unchanged" : "previous slot restored";
        }

        String note = pieceName() + " repaired in " + elapsedMs() + " ms; " + targetNote
                + (sawDurabilityDrop ? "; durability synced" : "; confirmed by the server reply");
        log("info", "EXE flow DONE: " + note);
        return result(true, false, null, note);
    }

    // ------------------------------------------------------- verified swap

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
            // v4.3.0 reserveHotbar: remember what the staging slot holds right
            // now - a refused swap changes NOTHING (reserved slot keeps its
            // item), while a misfire (the digit hit a slot under a moved
            // cursor) always does.
            stageBeforePress = port.hotbarView(hotbarE);
        }

        int containerSlot = 5 + armorIndex;
        pressVerifiedDigit(containerSlot, hotVk, hotLwjgl, restore);

        if (!restore) {
            waitArmorMovedToStage();
            armorMoved = true;
        } else {
            waitArmorBackOnBody(containerSlot, hotVk, hotLwjgl);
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
     * THE click-safety-critical method: aim the cursor at the armor slot and
     * press the staging slot's digit key - but ONLY after the game itself
     * confirms the armor slot as the hovered one AND the exchange is still a
     * pure two-way swap. The digit swaps THE HOVERED SLOT; an unverified
     * hover is a hard abort with nothing pressed (the 3.0.0 postmortem: the
     * old "continuing carefully" fallback is what dumped inventory items
     * into the hotbar).
     */
    private void pressVerifiedDigit(int containerSlot, int hotVk, int hotLwjgl, boolean restore)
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
                    + (restore ? " phase=restore" : " phase=unequip"));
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
                        // leaves everything untouched.
                        // v4.3.0 reserveHotbar: a RESERVED staging slot is
                        // ALLOWED to hold an item - that is the feature - but
                        // the displaced item still needs a free inventory slot
                        // to move to (a full inventory makes vanilla refuse
                        // the swap silently); the restore-side armor-slot
                        // check may accept a same-type occupant (the displaced
                        // armor the vanilla swap put there - a pure two-way
                        // exchange puts the repaired piece back).
                        if (!restore && port.hotbarView(hotbarE).isPresent()) {
                            if (!reserved()) {
                                throw new Abort("hotbar slot " + (hotbarE + 1)
                                        + " is no longer empty (picked something up?) - nothing "
                                        + "was pressed, nothing was moved");
                            }
                            if (!port.hasEmptyInventorySlot()) {
                                throw new Abort("the item in reserved hotbar slot "
                                        + (hotbarE + 1) + " has nowhere to go (no empty inventory "
                                        + "slot) - nothing was pressed, nothing was moved");
                            }
                        }
                        if (restore && port.armorView(armorIndex).isPresent() && !reserved()) {
                            throw new Abort("the " + pieceName() + "'s armor slot is "
                                    + "occupied again - nothing was pressed, nothing was moved");
                        }
                        // verified - announce the key to the guard and post it
                        if (guard) InputGuard.expectKey(hotLwjgl);
                        link.key(hotVk);
                        log("debug", "hover verified, digit " + (hotbarE + 1)
                                + (restore ? " pressed (restore)" : " pressed"));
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
                throw new Abort("could not aim the cursor at the " + pieceName()
                        + " slot (the game shows " + (hovered >= 0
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
            // v4.3.0 reserveHotbar: with a reserved staging slot the slot is
            // EXPECTED to hold an item. When nothing changed anywhere (the
            // armor is still equipped and the slot still holds exactly what it
            // held before the press), the server refused the swap - the precise
            // diagnosis; anything else is the 3.0.0 misfire (the digit hit the
            // slot under the player's moved cursor).
            if (armorSlotOccupied() && stage.sameStack(stageBeforePress)) {
                // nothing changed anywhere - a misfire always CHANGES the
                // staging slot (the hovered slot's item lands in it), so an
                // unchanged slot can only mean the server refused the swap
                throw new Abort("the server did not apply the swap - the " + pieceName()
                        + " is still equipped and reserved hotbar " + (hotbarE + 1)
                        + " still holds its previous item");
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
     */
    private void waitArmorBackOnBody(int containerSlot, int hotVk, int hotLwjgl)
            throws Abort, HelperLink.Failure {
        long deadline = System.currentTimeMillis() + ACTION_WAIT_MS;
        while (true) {
            checkCancelled();
            requirePlayer();
            if (armorSlotOccupied() && !armorInStage()) return;
            if (System.currentTimeMillis() > deadline) break;
            sleep(POLL_MS);
        }
        if (armorInStage() && !armorSlotOccupied()
                && port.screenKind() == GamePort.SCREEN_INVENTORY) {
            log("warn", "the restore digit did not land - aiming and pressing it once more");
            pressVerifiedDigit(containerSlot, hotVk, hotLwjgl, true);
            waitFor("armor back in its slot (retry)", ACTION_WAIT_MS, new Condition() {
                public boolean holds() {
                    return armorSlotOccupied() && !armorInStage();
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
     * Send the repair command with ONE real key press (v4.2.0): the exe
     * taps the mod's repair-macro keybind (default TAB, rebindable) and the
     * handler's client-tick drain sends {@code cfg.command} exactly like a
     * chat Enter would - the GuiScreen.sendChatMessage mirror (history +
     * ClientCommandHandler gate + C01PacketChatMessage). No chat screen is
     * ever opened, no text field exists, no WM_CHAR is typed; the send
     * is verified through the MacroSend marker.
     *
     * v4.2.1 DIRECT-MIRROR FALLBACK (the live 4.2.0-17 run, 15/15 flows):
     * in some environments the posted key press never ticks the keybind at
     * all - every other exe input works (the E/digit presses consumed by
     * an open GUI land, the armor-held select lands), but the no-screen
     * runTick keybind tick is eaten between PostMessage and KeyBinding
     * (OptiFine/5zig/mkb patch this exact surface). When the verification
     * window closes with no send, the flow asks the port for ONE direct
     * client-thread send of the same mirror (the identical C01 packet the
     * drain builds), re-checks arrivedAfter first and opens the drain
     * suppression window - the packet-level verification is unchanged and
     * the drain can never double-send. If the fallback is refused too, the
     * flow aborts with the drain's stage diagnostics.
     *
     * The verification is the {@link MacroSend} marker: the drain records
     * every send it makes and the flow waits for a send of EXACTLY the
     * expected command. If the press never lands (the key was rebound,
     * mouse-bound, or a screen swallowed it) or the command changed under
     * the flow (a config reload), nothing is confirmed and the flow aborts
     * cleanly - the same packet-level safety net the old typed-field
     * read-back provided, one level up.
     */
    private void macroRepairCommand() throws Abort, HelperLink.Failure {
        final int vk = port.macroKeyVk();
        if (vk < 0) {
            throw new Abort("the repair macro key is bound to a mouse button or"
                    + " unmappable - rebind it to a keyboard key (Options > Controls)");
        }
        waitScreenClear("before the macro key");
        // The reply queue may hold lines that arrived while the flow was
        // still swapping (teammates, broadcasts) - a success-looking line
        // that predates the command must never confirm a repair. Clear right
        // before the press: every line that lands afterwards is a plausible
        // reply to THIS command. (The residual window - an unrelated
        // matching line arriving between the send and the real reply - is
        // inherent to chat-based confirmation and mitigated by the synced
        // durability check; see the successPattern config comment.)
        REPLY_QUEUE.clear();
        MacroSend.clearSuppression();   // a stale fallback window must never
                                        // swallow THIS flow's own press
        final String command = cfg.command;
        final long fromMs = System.currentTimeMillis();
        link.key(vk);

        long deadline = System.currentTimeMillis() + MACRO_VERIFY_MS;
        while (true) {
            checkCancelled();
            requirePlayer();
            if (MacroSend.arrivedAfter(fromMs, command)) break;
            if (System.currentTimeMillis() > deadline) {
                // a send was already recorded in this window but does not
                // match: the command changed under the flow (config reload)
                // or a foreign send landed - the exact-string contract says
                // it is NEVER confirmed and the fallback must NOT pile a
                // second packet on top of it
                String foreign = MacroSend.sendSince(fromMs);
                if (foreign != null && !foreign.equals(command)) {
                    throw new Abort("the macro key press did not send \""
                            + command + "\" - it sent \"" + foreign
                            + "\" instead (the command changed under the flow)"
                            + " - nothing was confirmed - "
                            + MacroSend.describeWindow(fromMs));
                }
                if (port.directSendCommand(command, fromMs)) {
                    log("info", "the macro key press did not tick the repair-macro"
                            + " keybind in this environment (" + MacroSend.lastSendMode()
                            + " path) - the command went out through the vanilla"
                            + " chat-Enter mirror directly (identical C01 packet;"
                            + " " + MacroSend.describeWindow(fromMs) + ")");
                    break;
                }
                final String recorded = MacroSend.lastRecordedCommand();
                throw new Abort("the macro key press did not send \"" + command
                        + "\" - nothing was confirmed"
                        + (recorded == null ? " (no send recorded)"
                            : " (last send recorded: \"" + recorded + "\")")
                        + " - " + MacroSend.describeWindow(fromMs));
            }
            sleep(POLL_MS);
        }
        InputGuard.noteSentCommand(command);
        log("debug", "command sent (" + MacroSend.lastSendMode()
                + "): " + command);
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

    // ------------------------------------------------------- hold on failure

    /** True while the flow is inside the command stage (phase B + C). */
    private boolean commandStageActive;

    /**
     * v4.3.0 "Against The Odds" gate: hold ONLY a genuine repair failure
     * while the piece is staged. Never for test flows (they roll back for
     * the verdict), never for cancellations, never when the player is gone
     * (nothing meaningful can be held) - and only while the piece actually
     * sits in the staging slot.
     */
    private boolean shouldHold(Abort a) {
        if (!cfg.holdOnRepairFailure) return false;
        if (brain.isTestRunning() || cancelled.get()) return false;
        String m = a.getMessage();
        if (m == null) return false;
        if (m.contains("player inactive") || m.contains("cancelled by the host")
                || m.contains("interrupted")) {
            return false;
        }
        return armorInStage();
    }

    /**
     * The hold exit: the piece STAYS in the staging hotbar slot, the cursor
     * is restored and the screen closed (cleanupQuietly) - but NO swap-back,
     * NO held-slot restore, NO potion select. One red chat line follows.
     */
    private RepairBrain.NativeResult heldOnFailure(Abort a) {
        log("warn", "EXE flow: the repair failed at the command stage ("
                + a.getMessage() + ") - HOLDING the " + pieceName() + " in hotbar "
                + (hotbarE + 1) + " (no rollback; Against The Odds)");
        return result(false, permissionDenied, a.getMessage(),
                "HELD: the " + pieceName() + " stays in hotbar " + (hotbarE + 1)
                        + " - repair it and re-equip it manually", true);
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
            if (!armorMoved && !armorInStage() && armorSlotOccupied()) {
                // nothing (or only the server) moved the piece: just close our screen
                closeFlowScreen();
                if (misfireNote != null) {
                    log("warn", "EXE flow failed before the armor moved: " + a.getMessage());
                    return result(false, permissionDenied, a.getMessage(), misfireNote);
                }
                log("warn", "EXE flow failed before the swap (" + a.getMessage()
                        + ") - nothing to undo");
                return result(false, permissionDenied, a.getMessage(), "nothing was moved");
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
            // restore the previously held slot
            if (originalHeld >= 0 && originalHeld != hotbarE && heldNow() != originalHeld) {
                int vk = port.hotbarKeyVk(originalHeld);
                if (vk >= 0) link.key(vk);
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

    private int currentDamage() {
        RepairBrain.ItemView v = port.hotbarView(hotbarE);
        if (!v.isPresent()) {
            v = port.armorView(armorIndex);
        }
        return v.isPresent() ? v.damage : 0;
    }

    /** True when the server confirmed the repair by chat reply. */
    private boolean replyConfirmed;

    private boolean repairConfirmed(int beforeDamage) {
        if (replyConfirmed) return true;
        // durability of the staged piece dropping can only come from the server
        if (armorInStage()) {
            RepairBrain.ItemView v = port.hotbarView(hotbarE);
            if (v.damage < beforeDamage) {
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

    private int finalSlot() {
        if (cfg.preferHealPotion) {
            int heal = port.healPotionHotbarSlot();
            if (heal >= 0 && heal != hotbarE) return heal;
        }
        return originalHeld;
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

    /** v4.3.0 reserveHotbar: true when this flow's staging slot IS the reserved one. */
    private boolean reserved() {
        return cfg.reserveHotbarSlot >= 1 && cfg.reserveHotbarSlot == hotbarE + 1;
    }

    private RepairBrain.NativeResult result(boolean success, boolean permissionPass,
                                            String failReason, String note) {
        return result(success, permissionPass, failReason, note, false);
    }

    private RepairBrain.NativeResult result(boolean success, boolean permissionPass,
                                            String failReason, String note,
                                            boolean heldOnFailure) {
        return new RepairBrain.NativeResult(success, permissionPass, sawDurabilityDrop,
                failReason, lastReply, note, heldOnFailure);
    }

    private static void log(String level, String message) {
        String line = "[exe] " + message;
        if ("warn".equals(level)) LOG.warn(line);
        else if ("error".equals(level)) LOG.error(line);
        else if ("debug".equals(level)) LOG.debug(line);
        else LOG.info(line);
    }
}
