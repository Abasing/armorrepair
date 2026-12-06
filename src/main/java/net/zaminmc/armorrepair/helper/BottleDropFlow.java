package net.zaminmc.armorrepair.helper;

import net.zaminmc.armorrepair.RepairBrain;

/**
 * v4.3.0 EXE-mode BOTTLE DROP - empty glass bottles from the hotbar,
 * performed entirely with real input through the helper exe:
 *
 *   1. digit key    -> vanilla hotbar select + C09: the bottle is HELD
 *   2. VERIFY       -> the port must confirm the held slot holds exactly the
 *                      verified bottle stack (id AND count) - an unverified
 *                      state is a hard abort, never a press
 *   3. drop key     -> vanilla runTick Q path: EntityPlayerSP.dropOneItem
 *                      (C07 DROP_ITEM), ONE item per tap
 *   4. VERIFY       -> the slot's stack count must have dropped
 *                      (v4.4.3 whole-stack: steps 3+4 repeat until the slot
 *                      is EMPTY - the tap loop of a real player emptying a
 *                      stack, no modifier chord, works with every exe)
 *   5. digit key    -> the previously held slot is selected again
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
    private final boolean wholeStack;         // v4.4.3: tap until the slot is EMPTY
    private final Listener listener;
    private final boolean heldNeedsSelect;
    private final java.util.concurrent.atomic.AtomicBoolean cancelled =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static final long ACTION_WAIT_MS = 450;
    private static final long SCREEN_WAIT_MS = 600;
    private static final long POLL_MS = 5;
    /** Whole-stack tap-loop bound (glass bottles never stack this high). */
    private static final int MAX_TAPS = 64;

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
        this.heldNeedsSelect = originalHeld != bottleSlot;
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

        int slotVk = port.hotbarKeyVk(bottleSlot);
        if (slotVk < 0) {
            throw new Abort("hotbar slot " + (bottleSlot + 1)
                    + " is bound to a mouse button - cannot select it with the helper");
        }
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

        // 1. select the bottle slot (skipped when it is already held)
        if (heldNeedsSelect) {
            link.key(slotVk);
            waitFor("bottle held", ACTION_WAIT_MS, new Condition() {
                public boolean holds() {
                    return port.heldSlot() == bottleSlot;
                }
            });
        }

        // 2. VERIFY: the held slot holds exactly the verified bottle stack
        RepairBrain.ItemView held = port.hotbarView(bottleSlot);
        if (!held.isPresent() || held.id != bottleView.id || held.count != bottleView.count) {
            throw new Abort("the held stack is not the verified bottle (slot "
                    + (bottleSlot + 1) + " now holds " + held + ") - nothing was dropped");
        }

        // 3+4. the drop, the vanilla Q path - one item per tap, verified
        // after every tap. v4.4.3 whole-stack: tap until the slot is EMPTY
        // (a real player taps Q once per item; no modifier chord is needed,
        // so this works with every helper exe version).
        if (wholeStack) {
            for (int taps = 0; ; taps++) {
                RepairBrain.ItemView before = port.hotbarView(bottleSlot);
                if (!before.isPresent() || before.id != bottleView.id) {
                    break; // the slot is empty (or holds something else) - done
                }
                if (taps >= MAX_TAPS) {
                    throw new Abort("the bottle stack did not empty after " + MAX_TAPS
                            + " drop presses - stopping, the rest stays");
                }
                link.key(dropVk);
                final int beforeCount = before.count;
                waitFor("bottle dropped", ACTION_WAIT_MS, new Condition() {
                    public boolean holds() {
                        RepairBrain.ItemView now = port.hotbarView(bottleSlot);
                        return !now.isPresent() || now.count < beforeCount;
                    }
                });
            }
        } else {
            link.key(dropVk);
            waitFor("bottle dropped", ACTION_WAIT_MS, new Condition() {
                public boolean holds() {
                    RepairBrain.ItemView now = port.hotbarView(bottleSlot);
                    return !now.isPresent() || now.count < bottleView.count;
                }
            });
        }

        // 5. restore the previously held slot
        if (heldNeedsSelect && originalHeld >= 0) {
            int vk = port.hotbarKeyVk(originalHeld);
            if (vk >= 0 && port.heldSlot() != originalHeld) {
                link.key(vk);
            }
        }
        String note = wholeStack
                ? "dropped the empty-bottle stack from hotbar slot " + (bottleSlot + 1)
                : "dropped the empty bottle from hotbar slot " + (bottleSlot + 1);
        return new RepairBrain.NativeResult(true, null, note);
    }

    /** Best-effort restore of the player's held slot, then the failure. */
    private RepairBrain.NativeResult fail(String message) {
        try {
            if (heldNeedsSelect && originalHeld >= 0 && port.playerActive()
                    && port.heldSlot() == bottleSlot && link.isAlive()) {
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
