package net.zaminmc.armorrepair.bow;

/**
 * THE BOW HELPER ENGINE - the pure state machine behind the bow-boost
 * helper (v4.6.0). No Minecraft imports: every read comes through
 * {@link BowPort}, every action goes out through it. One tick() call per
 * client tick from the client thread.
 *
 * WHAT IT DOES (and what it never does):
 *
 *   - It watches the player's MANUAL bow draws (the vanilla use-item state's
 *     edges) and records the draw duration with System.nanoTime() precision.
 *     Only complete, uninterrupted draw-and-release cycles in the valid
 *     range are recorded - a screen opening, a death or an item switch
     *     mid-draw voids the cycle.
 *   - After a manual release the burst is ARMED for a short window: while
 *     the activation key (default Left Ctrl) is physically held together
 *     with a held bow, the engine repeats the recorded duration -
 *     press the real right mouse button through the helper exe (MBTN),
 *     hold for exactly the recorded draw duration, release, wait the
 *     player's own observed release-to-next-draw gap (the manual rhythm),
 *     and fire again, for as long as the activation key stays held.
 *   - Fresh mode always repeats the most recent valid recording; Best mode
 *     repeats the persisted stored duration (with no reliable boost
 *     evaluation available client-side, Best currently stores the latest
 *     recording - the evaluation itself is deliberately out of scope).
 *   - It NEVER touches the camera, the yaw/pitch, the movement or the
 *     server protocol: the player aims, the vanilla client sends every
 *     packet its own use-item lifecycle produces.
 *
 * STATE MACHINE:
 *
 *   IDLE --(use edge: a player draw starts)--> MANUAL
 *   IDLE --(armed + activation held)----------> SIM_GAP
 *   MANUAL --(release edge: valid duration)--> IDLE (record + arm)
 *   SIM_GAP --(gap elapsed)-------------------> SIM_WAIT_USE (press MBTN)
 *   SIM_WAIT_USE --(use edge: charge started)-> SIM_DRAW
 *   SIM_DRAW --(held >= recorded duration)----> SIM_GAP (release MBTN)
 *   SIM_GAP --(the player draws themselves)---> MANUAL
 *   any state --(a condition drops)-----------> IDLE (release + cleanup)
 *
 * The vanilla right-click cooldown (rightClickDelayTimer, 4 ticks) is
 * honored: the next automated press never lands inside it - that is a real
 * Minecraft mechanic the cadence must respect, not an invented pacing rule.
 */
public final class BowHelper {

    // ---------------------------------------------------------------- states
    private static final int IDLE = 0;         // watching for player draws
    private static final int MANUAL = 1;       // a player draw is in progress
    private static final int SIM_GAP = 2;      // waiting the gap before the next automated draw
    private static final int SIM_WAIT_USE = 3; // our press is out, the charge has not started yet
    private static final int SIM_DRAW = 4;     // the automated draw is charging

    // ------------------------------------------------------------- constants
    /** A shorter cycle is an accidental click, not a draw - never recorded. */
    static final long MIN_DRAW_MS = 60;
    /** Anything longer than this is not a bow draw. */
    static final long MAX_DRAW_MS = 15000;
    /** How long the charge has to start after our simulated press. */
    static final long SIM_USE_WINDOW_MS = 800;
    /**
     * The vanilla rightClickDelayTimer is 4 ticks: a use action is only
     * accepted 200 ms after the previous one started. The next automated
     * press is scheduled at least this long after the last draw START.
     */
    static final long RIGHT_CLICK_COOLDOWN_MS = 220;
    /** After a manual release, the activation key arms the burst this long. */
    static final long ARM_WINDOW_MS = 5000;
    /** An observed release-to-next-draw gap longer than this is no rhythm. */
    static final long GAP_MAX_MS = 2000;

    // ------------------------------------------------------- recorded state
    /** The most recent valid manual draw (Fresh repeats this). */
    private long latestDrawMs = -1;
    /** Best's stored duration - persisted through the port on every record. */
    private long bestDrawMs = -1;
    /** The player's own observed release-to-next-draw gap (the rhythm). */
    private long lastGapMs = -1;
    /** Best loaded from the config once (lazy - the port may not be ready at construction). */
    private boolean bestLoaded;
    /** Status counters (for /bowhelper status). */
    private long recordedCount;
    private long firedCount;

    // ------------------------------------------------------- transient state
    private int state = IDLE;
    /** The last tick's use-item state - the edge detector. */
    private boolean lastInUse;
    private long manualStartNanos;
    /** Whether the activation key may start a burst right now. */
    private long armedUntilNanos;
    /** Our simulated right button is held (never leave it stuck). */
    private boolean simButtonDown;
    private long simUseDeadlineNanos;
    private long simDrawStartMs;
    private long simGapUntilMs;
    /** The manual release time the gap measurement runs from. */
    private boolean gapRefArmed;
    private long releaseRefMs;
    /** The duration the last chat line reported (no duplicate lines). */
    private long lastChatReportedMs = -1;
    /** The mode read at tick start (fresh | best). */
    private String mode = "fresh";

    // ------------------------------------------------------------- tick

    /** One client tick. Every decision goes through the port. */
    public void tick(BowPort port) {
        mode = port.mode();
        if (!bestLoaded) {
            bestLoaded = true;
            bestDrawMs = port.loadBest();
            if (bestDrawMs > 0) {
                port.note("Best loaded from the config: " + bestDrawMs + " ms");
            }
        }

        boolean inUse = port.itemInUse();
        boolean useEdge = inUse && !lastInUse;      // a draw started
        boolean releaseEdge = !inUse && lastInUse;  // a draw ended (the shot)
        lastInUse = inUse;

        if (!port.enabled()) {
            cleanup(port, "the bow helper is disabled");
            return;
        }

        switch (state) {
            case IDLE:
                tickIdle(port, useEdge);
                break;
            case MANUAL:
                tickManual(port, releaseEdge);
                break;
            case SIM_GAP:
                tickSimGap(port, useEdge);
                break;
            case SIM_WAIT_USE:
                tickSimWaitUse(port, useEdge);
                break;
            case SIM_DRAW:
                tickSimDraw(port, releaseEdge);
                break;
            default:
                state = IDLE;
                break;
        }
    }

    // -------------------------------------------------------------- IDLE

    private void tickIdle(BowPort port, boolean useEdge) {
        if (useEdge) {
            if (simButtonDown) {
                // our own press from a cycle that was just cleaned up -
                // the use it started is not a player recording
                port.note("a use started right after a cleanup release - ignored");
                return;
            }
            // the player started a draw - measure the gap from their own
            // rhythm first (the release-to-draw time), then record it
            if (gapRefArmed) {
                gapRefArmed = false;
                long gap = System.currentTimeMillis() - releaseRefMs;
                if (gap >= 0 && gap <= GAP_MAX_MS) {
                    lastGapMs = gap;
                    port.note("the manual rhythm gap is now " + gap + " ms");
                }
            }
            manualStartNanos = System.nanoTime();
            state = MANUAL;
            return;
        }
        // the burst trigger: armed by a manual release + the activation
        // key physically held right now
        if (armedUntilNanos > 0) {
            if (System.nanoTime() >= armedUntilNanos) {
                armedUntilNanos = 0;
                port.note("the burst window expired without the activation key");
                return;
            }
            long duration = automationDuration();
            if (duration > 0 && canAutomate(port)) {
                startBurst(port, duration);
            }
        }
    }

    // ------------------------------------------------------------- MANUAL

    private void tickManual(BowPort port, boolean releaseEdge) {
        // an interrupted draw is not a recording
        if (!port.playerActive() || port.screenOpen()) {
            port.note("the manual draw was interrupted (screen / death) - not recorded");
            state = IDLE;
            gapRefArmed = false;
            return;
        }
        if (!port.holdingBow()) {
            port.note("the player switched away mid-draw - not recorded");
            state = IDLE;
            gapRefArmed = false;
            return;
        }
        if (releaseEdge) {
            long durMs = (System.nanoTime() - manualStartNanos) / 1000000L;
            if (durMs < MIN_DRAW_MS || durMs > MAX_DRAW_MS) {
                port.note("a " + durMs + " ms cycle is outside the valid draw"
                        + " range (" + MIN_DRAW_MS + ".." + MAX_DRAW_MS + ") - not recorded");
            } else {
                record(port, durMs);
            }
            state = IDLE;
            releaseRefMs = System.currentTimeMillis();
            gapRefArmed = true;
            // the burst arms now: the activation key held within the window
            // starts the automated shots
            armedUntilNanos = System.nanoTime() + ARM_WINDOW_MS * 1000000L;
        }
    }

    /** One valid recording - Fresh's latest and Best's stored value. */
    private void record(BowPort port, long durMs) {
        recordedCount++;
        boolean changed = durMs != latestDrawMs;
        latestDrawMs = durMs;
        bestDrawMs = durMs;
        port.persistBest(bestDrawMs);
        port.note("recorded a " + durMs + " ms manual draw (best " + bestDrawMs
                + " ms, mode " + mode + ", recordings " + recordedCount + ")");
        if (changed && durMs != lastChatReportedMs) {
            lastChatReportedMs = durMs;
            port.chat("info", "Bow helper recorded a " + durMs + " ms draw (mode "
                    + mode + ", best " + bestDrawMs + " ms) - hold the"
                    + " activation key to repeat it");
        }
    }

    // ------------------------------------------------------------ SIM_GAP

    private void tickSimGap(BowPort port, boolean useEdge) {
        if (!canAutomate(port)) {
            cleanup(port, "a condition dropped during the gap");
            return;
        }
        if (useEdge) {
            // the player started their OWN draw during the gap - hand
            // control back to the recorder; the new recording updates the
            // durations and re-arms the burst on its release
            port.note("the player drew during the gap - recording that draw instead");
            state = MANUAL;
            manualStartNanos = System.nanoTime();
            return;
        }
        if (System.currentTimeMillis() >= simGapUntilMs) {
            pressButton(port);
        }
    }

    // -------------------------------------------------------- SIM_WAIT_USE

    private void tickSimWaitUse(BowPort port, boolean useEdge) {
        if (!canAutomate(port)) {
            cleanup(port, "a condition dropped while the draw was starting");
            return;
        }
        if (useEdge) {
            simDrawStartMs = System.currentTimeMillis();
            state = SIM_DRAW;
            port.note("the automated draw is charging (" + automationDuration() + " ms)");
            return;
        }
        if (System.nanoTime() > simUseDeadlineNanos) {
            releaseButton(port);
            armedUntilNanos = 0;
            state = IDLE;
            port.note("the automated draw never started (the press did not land)"
                    + " - automation stopped; draw manually to restart");
        }
    }

    // ------------------------------------------------------------ SIM_DRAW

    private void tickSimDraw(BowPort port, boolean releaseEdge) {
        if (!canAutomate(port)) {
            cleanup(port, "a condition dropped mid-draw");
            return;
        }
        long held = System.currentTimeMillis() - simDrawStartMs;
        long duration = automationDuration();
        if (held >= duration || releaseEdge) {
            if (releaseEdge && held < duration) {
                port.note("the charge ended early by the game after " + held
                        + " ms (target " + duration + " ms) - the shot counts");
            }
            releaseButton(port);
            firedCount++;
            port.note("automated shot fired (held " + held + " ms, target "
                    + duration + " ms, shots " + firedCount + ")");
            state = SIM_GAP;
            long gap = lastGapMs >= 0 ? lastGapMs : 0;
            long nextDown = System.currentTimeMillis() + gap;
            long earliestNext = simDrawStartMs + RIGHT_CLICK_COOLDOWN_MS;
            if (nextDown < earliestNext) {
                nextDown = earliestNext;   // the vanilla right-click cooldown
            }
            simGapUntilMs = nextDown;
        }
    }

    // ------------------------------------------------------------ plumbing

    private void startBurst(BowPort port, long duration) {
        long gap = lastGapMs >= 0 ? lastGapMs : 0;
        simGapUntilMs = System.currentTimeMillis() + gap;
        state = SIM_GAP;
        port.note("automation started: mode " + mode + ", draw " + duration
                + " ms, gap " + gap + " ms (hold the activation key)");
    }

    private void pressButton(BowPort port) {
        try {
            port.mouseRightDown();
        } catch (BowPort.BowActionException e) {
            simButtonDown = false;
            armedUntilNanos = 0;
            state = IDLE;
            port.note("the helper refused the draw (" + e.getMessage()
                    + ") - automation stopped");
            port.chat("fail", "Bow helper: the helper exe refused the draw ("
                    + e.getMessage() + ") - draw manually to restart");
            return;
        }
        simButtonDown = true;
        simUseDeadlineNanos = System.nanoTime() + SIM_USE_WINDOW_MS * 1000000L;
        state = SIM_WAIT_USE;
    }

    private void releaseButton(BowPort port) {
        simButtonDown = false;
        try {
            port.mouseRightUp();
        } catch (Throwable t) {
            port.note("the right-button release failed (" + t + ")");
        }
    }

    /** Every automation condition, checked on every automated tick. */
    private boolean canAutomate(BowPort port) {
        return port.playerActive()
                && !port.screenOpen()
                && port.holdingBow()
                && port.bowKeyHeld()
                && port.arrowsAvailable()
                && !port.bowAboutToBreak();
    }

    /**
     * Every exit path lands here: the simulated button released (an UP
     * always succeeds at the exe level - a held button can never stay
     * stuck), the burst disarmed, the state back to IDLE. Fresh's latest
     * recording and Best's stored value are preserved.
     */
    private void cleanup(BowPort port, String reason) {
        boolean released = false;
        if (simButtonDown) {
            releaseButton(port);
            released = true;
        }
        if (state != IDLE) {
            port.note("automation stopped (" + reason + ")"
                    + (released ? " - the simulated right button was released" : ""));
            if (released && state == SIM_DRAW) {
                port.chat("fail", "Bow helper stopped mid-draw (" + reason
                        + ") - the right button was released");
            }
        }
        state = IDLE;
        armedUntilNanos = 0;
        gapRefArmed = false;
    }

    /** The duration the automated shots repeat, per the configured mode. */
    private long automationDuration() {
        if ("best".equalsIgnoreCase(mode)) {
            return bestDrawMs;
        }
        return latestDrawMs;
    }

    // -------------------------------------------------------------- status

    /** The most recent valid manual draw of this session (-1 = none). */
    public long getLatestDrawMs() {
        return latestDrawMs;
    }

    /** Best's stored duration (-1 = none). */
    public long getBestDrawMs() {
        return bestDrawMs;
    }

    /** The observed manual rhythm gap (-1 = none observed yet). */
    public long getLastGapMs() {
        return lastGapMs;
    }

    /** How many valid manual draws were recorded (this session). */
    public long getRecordedCount() {
        return recordedCount;
    }

    /** How many automated shots were fired (this session). */
    public long getFiredCount() {
        return firedCount;
    }

    /** The current state, for /bowhelper status. */
    public String stateName() {
        switch (state) {
            case IDLE: return "idle";
            case MANUAL: return "recording a manual draw";
            case SIM_GAP: return "waiting the gap";
            case SIM_WAIT_USE: return "starting the automated draw";
            case SIM_DRAW: return "automated draw in progress";
            default: return "?";
        }
    }

    /** /bowhelper reset: forget every recording (and persist the clear). */
    public void resetRecordings(BowPort port) {
        latestDrawMs = -1;
        bestDrawMs = -1;
        lastGapMs = -1;
        recordedCount = 0;
        firedCount = 0;
        lastChatReportedMs = -1;
        armedUntilNanos = 0;
        cleanup(port, "recordings reset");
        port.persistBest(-1);
    }
}
