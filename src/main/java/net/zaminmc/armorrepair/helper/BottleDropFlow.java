package net.zaminmc.armorrepair.helper;

import net.zaminmc.armorrepair.RepairBrain;

/**
 * v4.3.0 EXE-mode BOTTLE DROP - empty glass bottles from the hotbar,
 * performed entirely with real input through the helper exe. v4.4.4: the
 * op covers EVERY hotbar slot that holds the verified bottle id, so one
 * calm window clears the whole hotbar:
 *
 *   1. SCAN         -> every hotbar slot still holding the verified bottle
 *                      id (re-verified HERE, before any press); a slot
 *                      bound to a mouse button aborts the whole op
 *   2. digit key    -> vanilla hotbar select + C09: the bottle is HELD
 *   3. VERIFY       -> the slot must still hold the bottle (id match) - an
 *                      unverified state is a hard abort, never a press
 *   4. drop key     -> vanilla runTick Q path: EntityPlayerSP.dropOneItem.
 *                      v4.4.4 whole-stack: ONE real Ctrl+Q chord (MCHORD,
 *                      helper 4.2.0+) empties the stack in a single press -
 *                      a helper that predates it falls back to the v4.4.3
 *                      tap loop (one item per tap, works with every exe)
 *   5. VERIFY       -> the slot's stack count must have dropped
 *                      (steps 2-5 repeat per remaining bottle slot)
 *   6. digit key    -> the previously held slot is selected again, ONCE
 *
 * NO screens are opened, the cursor is never touched, no guard is needed
 * (nothing is pressed while any screen is open - the brain only starts this
 * op with a clear screen). Every step verifies through the {@link GamePort};
 * the exe only ever posts keys - the vanilla client builds every packet.
 *
 * Like {@link NativeFlow}, this class has NO Minecraft imports: everything
 * it needs to know comes through the port and everything it does goes
 * through the link - which is what lets the headless test run the REAL op
 * against the vanilla-mechanics simulator.
 */
public final class BottleDropFlow implements Runnable {

    public interface Listener {
        /** Called exactly once when the op ends (executor thread). */
        void onDropFinished(RepairBrain.NativeResult result);
    }

    private final GamePort port;
    private final HelperLink link;
    private final int bottleSlot;             // hotbar index 0-8
    private final RepairBrain.ItemView bottleView; // the verified bottle stack
    private final int originalHeld;           // the held slot to restore
    private final boolean wholeStack;         // v4.4.3: the WHOLE stack per slot
    private final Listener listener;
    private final java.util.concurrent.atomic.AtomicBoolean cancelled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static final long ACTION_WAIT_MS = 450;
    private static final long SCREEN_WAIT_MS = 600;
    private static final long POLL_MS = 5;
    /** Whole-stack press bound (glass bottles never stack this high). */
    private static final int MAX_TAPS = 64;
    /** Left Windows control - the vanilla whole-stack drop modifier. */
    private static final int VK_CONTROL = 0xA2;

    /** Production constructor: the real client port and helper link. */
    public BottleDropFlow(int bottleSlot, RepairBrain.ItemView bottleView,
                          int originalHeld, boolean wholeStack, Listener listener) {
        this(McPort.INSTANCE, BridgeLink.INSTANCE, bottleSlot, bottleView,
                originalHeld, wholeStack, listener);
    }

    /** Full constructor - the headless test injects its simulator here. */
    BottleDropFlow(GamePort port, HelperLink link, int bottleSlot,
                   RepairBrain.ItemView bottleView, int originalHeld, boolean wholeStack,
                   Listener listener) {
        this.port = port;
        this.link = link;
        this.bottleSlot = bottleSlot;
        this.bottleView = bottleView;
        this.originalHeld = originalHeld;
        this.wholeStack = wholeStack;
        this.listener = listener;
    }

    /** Cancel from the host (world/player changed). */
    public void cancel() {
        cancelled.set(true);
    }

    @Override
    public void run() {
        RepairBrain.NativeResult result;
        try {
            result = execute();
        } catch (Abort a) {
            result = fail(a.getMessage());
        } catch (HelperLink.Failure he) {
            result = fail("the helper exe failed mid-drop: " + he.getMessage());
        } catch (Throwable t) {
            result = fail("internal error: " + t);
        }
        if (listener != null) listener.onDropFinished(result);
    }

    private RepairBrain.NativeResult execute()
            throws Abort, HelperLink.Failure {
        requirePlayer();
        String err = link.ensureAlive();
        if (err != null) throw new Abort("helper unavailable: " + err);

        int dropVk = port.dropKeyVk();
        if (dropVk < 0) {
            throw new Abort("the drop key (default Q) is bound to a mouse button -"
                    + " rebind it to a keyboard key (Options > Controls)");
        }

        // the vanilla Q path only acts with no screen open - wait for calm
        waitFor("no screen open", SCREEN_WAIT_MS, new Condition() {
            public boolean holds() {
                return port.screenKind() == GamePort.SCREEN_NONE;
            }
        });

        // v4.4.4: the op covers EVERY hotbar slot that still holds the
        // verified bottle id - the brain verified one slot from its
        // snapshot; this scan re-verifies each slot RIGHT HERE before any
        // press, so the whole hotbar clears within ONE op (one held-slot
        // round trip per slot, the held item restored once at the end).
        // A slot bound to a mouse button aborts the whole op (checked up
        // front, same rule as every version before).
        java.util.List<Integer> slots = new java.util.ArrayList<Integer>();
        for (int i = 0; i < 9; i++) {
            RepairBrain.ItemView v = port.hotbarView(i);
            if (v != null && v.isPresent() && v.id == bottleView.id) {
                if (port.hotbarKeyVk(i) < 0) {
                    throw new Abort("hotbar slot " + (i + 1)
                            + " is bound to a mouse button - cannot select it with the helper");
                }
                slots.add(i);
            }
        }
        if (slots.isEmpty()) {
            throw new Abort("no hotbar slot holds the verified bottle anymore"
                    + " - nothing was dropped");
        }

        int dropped = 0;
        java.util.List<Integer> droppedSlots = new java.util.ArrayList<Integer>();
        for (final int slot : slots) {
            // 1. select the slot (skipped when it is already held)
            if (port.heldSlot() != slot) {
                link.key(port.hotbarKeyVk(slot));
                waitFor("bottle held", ACTION_WAIT_MS, new Condition() {
                    public boolean holds() {
                        return port.heldSlot() == slot;
                    }
                });
            }

            // 2. VERIFY: the slot still holds the bottle (id match; the
            //    count may have changed since the snapshot - the op drops
            //    what is actually there, never more)
            RepairBrain.ItemView held = port.hotbarView(slot);
            if (!held.isPresent() || held.id != bottleView.id) {
                throw new Abort("slot " + (slot + 1) + " does not hold the verified"
                        + " bottle anymore (" + held + ") - stopping with " + dropped
                        + " bottle(s) dropped");
            }

            // 3+4. empty the slot, the vanilla Q path
            dropped += dropStack(slot, dropVk, held.count);
            droppedSlots.add(slot);
        }

        // 5. restore the previously held slot - once, at the very end
        if (originalHeld >= 0 && port.heldSlot() != originalHeld) {
            int vk = port.hotbarKeyVk(originalHeld);
            if (vk >= 0) {
                link.key(vk);
            }
        }
        return new RepairBrain.NativeResult(true, null, "dropped " + dropped
                + " empty bottle(s) from hotbar slot(s) " + slotNames(droppedSlots));
    }

    /**
     * Empty ONE verified slot. v4.4.4 whole-stack: ONE real Ctrl+Q chord
     * (helper 4.2.0+) drops the entire stack in a single press - a helper
     * that predates MCHORD answers false and the flow taps the drop key
     * once per item instead, so every helper version works. Whatever the
     * first press leaves behind is finished by verified taps.
     *
     * @return the number of bottles that left the slot
     */
    private int dropStack(final int slot, int dropVk, int startCount)
            throws Abort, HelperLink.Failure {
        boolean chordTried = false;
        int presses = 0;
        while (true) {
            RepairBrain.ItemView before = port.hotbarView(slot);
            if (!before.isPresent() || before.id != bottleView.id) {
                break;   // the slot is empty (or holds something else) - done
            }
            if (++presses > MAX_TAPS) {
                throw new Abort("the bottle stack did not empty after " + MAX_TAPS
                        + " drop presses - stopping, the rest stays");
            }
            if (wholeStack && !chordTried) {
                // v4.4.4: ONE real Ctrl+Q chord (helper 4.2.0+) empties the
                // whole stack; a pre-MCHORD helper answers false and the
                // flow finishes the stack with plain taps (v4.4.3 behaviour)
                chordTried = true;
                if (link.chord(VK_CONTROL, dropVk)) {
                    waitForCountDrop(slot, before.count);
                    continue;
                }
            } else if (!wholeStack && presses > 1) {
                break;   // one-item mode: exactly ONE item per op (v4.3.0)
            }
            link.key(dropVk);
            waitForCountDrop(slot, before.count);
        }
        RepairBrain.ItemView end = port.hotbarView(slot);
        return startCount - (end.isPresent() && end.id == bottleView.id
                ? end.count : 0);
    }

    /** The stack count must have dropped (verified after EVERY press). */
    private void waitForCountDrop(final int slot, final int beforeCount)
            throws Abort {
        waitFor("bottle dropped", ACTION_WAIT_MS, new Condition() {
            public boolean holds() {
                RepairBrain.ItemView now = port.hotbarView(slot);
                return !now.isPresent() || now.count < beforeCount;
            }
        });
    }

    /** "6" for one slot, "6+7" for several - for the result note. */
    private static String slotNames(java.util.List<Integer> slots) {
        StringBuilder sb = new StringBuilder();
        for (int s : slots) {
            if (sb.length() > 0) sb.append('+');
            sb.append(s + 1);
        }
        return sb.toString();
    }

    /** Best-effort restore of the player's held slot, then the failure. */
    private RepairBrain.NativeResult fail(String message) {
        try {
            if (originalHeld >= 0 && port.playerActive()
                    && port.heldSlot() != originalHeld && link.isAlive()) {
                int vk = port.hotbarKeyVk(originalHeld);
                if (vk >= 0) link.key(vk);
            }
        } catch (Throwable ignored) {
            // best effort - the helper may already be gone
        }
        return new RepairBrain.NativeResult(false, message, null);
    }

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
        try {
            while (!cond.holds()) {
                if (cancelled.get()) {
                    throw new Abort("cancelled by the host");
                }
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

    private void requirePlayer() throws Abort {
        if (!port.playerActive()) {
            throw new Abort("player inactive (death/disconnect/world change)");
        }
    }
}
