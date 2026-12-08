package net.zaminmc.armorrepair;

/**
 * v4.5.0 MANUAL-MODE PROFILING - the "sorta machine learning" the repair
 * flow asked for, as a pure (Minecraft-free) state tracker so the headless
 * suite can verify it.
 *
 * In MANUAL mode the flow stages the piece into the repair slot and holds
 * it; the player then presses THEIR repair key (the macro key, default TAB)
 * after their own natural delay and the piece is worn back. The profile
 * RECORDS that behaviour and can REPLAY it:
 *
 *   - recordSample(delayTicks, source): called when the player's repair
 *     lands during the watch. delayTicks is the time between the hold and
 *     the observed action (the exact macro-key press tick for "macro"
 *     samples, the damage-drop tick for "chat" samples - a typed command
 *     has no observable key press). source is "macro" or "chat".
 *
 *   - learnedDelayTicks(): the MEDIAN of the most recent samples (the last
 *     8), clamped to [MIN_DELAY_TICKS, MAX_DELAY_TICKS]. The median keeps a
 *     single bad fight (a 9 s panic repair next to 2 s repairs) from
 *     moving the replay; because the window rolls, every new sample
 *     continuously adjusts the learned delay - the requested "adjusts
 *     continuously" behaviour - while an EMA is tracked alongside for the
 *     /armorrepair profile status readout.
 *
 *   - noteReplaySent/noteReplayResult: the replay's own bookkeeping, so the
 *     status can show how often the mimicry actually repaired the piece.
 *
 * The on/off option lives in the config (manualProfile, /armorrepair
 * profile on|off): when ON the flow replays the learned press after the
 * learned delay (manual mode becomes "slight auto"); when OFF nothing is
 * replayed, but the samples are STILL recorded - the profile keeps
 * improving in the background either way, exactly as requested.
 *
 * Persistence (ArmorRepairConfig.loadManualProfile/saveManualProfile) keeps
 * the whole profile across restarts as plain arrays in
 * config/armorrepair-profile.cfg.
 */
public final class ManualProfile {

    /** The replay never fires earlier than this (the first syncs need a moment). */
    public static final int MIN_DELAY_TICKS = 10;   // 0.5 s
    /** A learned delay beyond this is meaningless to mimic (the watch itself waits). */
    public static final int MAX_DELAY_TICKS = 160;  // 8 s
    /** The rolling window the median is computed over. */
    public static final int MEDIAN_WINDOW = 8;
    /** Ring capacity. */
    public static final int MAX_SAMPLES = 16;

    private final int[] delays = new int[MAX_SAMPLES];
    private final String[] sources = new String[MAX_SAMPLES];
    private int head;      // next write index (ring)
    private int count;     // valid samples (<= MAX_SAMPLES)
    private int emaTicks = -1;
    private int minDelay = Integer.MAX_VALUE;
    private int maxDelay = Integer.MIN_VALUE;

    public int replaysSent;
    public int replaySuccesses;
    public int playerSamples;   // source "macro"
    public int chatSamples;     // source "chat"

    private boolean dirty;

    /** Record one observed manual repair. Out-of-range delays are clamped. */
    public void recordSample(int delayTicks, String source) {
        int d = Math.max(1, delayTicks);
        String src = "chat".equals(source) ? "chat" : "macro";
        delays[head] = d;
        sources[head] = src;
        head = (head + 1) % MAX_SAMPLES;
        if (count < MAX_SAMPLES) count++;
        if (d < minDelay) minDelay = d;
        if (d > maxDelay) maxDelay = d;
        // EMA with alpha ~0.34 (integer math): ema + (sample - ema) / 3
        emaTicks = emaTicks < 0 ? d : emaTicks + (d - emaTicks) / 3;
        if ("macro".equals(src)) playerSamples++;
        else chatSamples++;
        dirty = true;
    }

    /** True once at least one sample exists (the replay needs something to mimic). */
    public boolean hasData() {
        return count > 0;
    }

    /**
     * The delay the replay mimics: the median of the last
     * {@link #MEDIAN_WINDOW} samples, clamped. 0 = not enough data.
     */
    public int learnedDelayTicks() {
        if (count == 0) return 0;
        int n = Math.min(MEDIAN_WINDOW, count);
        int[] window = new int[n];
        for (int i = 0; i < n; i++) {
            int idx = (head - 1 - i + MAX_SAMPLES * 2) % MAX_SAMPLES;
            window[i] = delays[idx];
        }
        java.util.Arrays.sort(window);
        int median = (n % 2 == 1) ? window[n / 2]
                : (window[n / 2 - 1] + window[n / 2]) / 2;
        return Math.max(MIN_DELAY_TICKS, Math.min(MAX_DELAY_TICKS, median));
    }

    /** The exponential average, for the status readout (-1 = none yet). */
    public int emaDelayTicks() {
        return emaTicks;
    }

    /** Shortest / longest observed delay (Integer.MIN/MAX = none yet). */
    public int minObserved() {
        return minDelay;
    }

    public int maxObserved() {
        return maxDelay;
    }

    /** Number of stored samples (<= MAX_SAMPLES). */
    public int sampleCount() {
        return count;
    }

    /** Source of the i-th most recent sample ("macro"/"chat"). */
    public String recentSource(int i) {
        if (i < 0 || i >= count) return "";
        int idx = (head - 1 - i + MAX_SAMPLES * 2) % MAX_SAMPLES;
        return sources[idx] == null ? "macro" : sources[idx];
    }

    /** Delay of the i-th most recent sample. */
    public int recentDelay(int i) {
        if (i < 0 || i >= count) return -1;
        int idx = (head - 1 - i + MAX_SAMPLES * 2) % MAX_SAMPLES;
        return delays[idx];
    }

    public void noteReplaySent() {
        replaysSent++;
        dirty = true;
    }

    public void noteReplayResult(boolean repaired) {
        if (repaired) replaySuccesses++;
        dirty = true;
    }

    public boolean isDirty() {
        return dirty;
    }

    public void clearDirty() {
        dirty = false;
    }

    /** Forget everything (the /armorrepair profile reset path). */
    public void reset() {
        head = 0;
        count = 0;
        emaTicks = -1;
        minDelay = Integer.MAX_VALUE;
        maxDelay = Integer.MIN_VALUE;
        replaysSent = 0;
        replaySuccesses = 0;
        playerSamples = 0;
        chatSamples = 0;
        dirty = true;
    }

    /** One human status line for /armorrepair profile. */
    public String summary() {
        if (count == 0) {
            return "no samples yet - repair a piece manually and the profile learns";
        }
        return count + " samples (median " + String.format("%.1f",
                learnedDelayTicks() / 20.0) + "s, avg " + (emaTicks < 0 ? "-"
                : String.format("%.1f", emaTicks / 20.0)) + "s, range "
                + (minDelay / 20.0) + "-" + (maxDelay / 20.0) + "s, "
                + playerSamples + " key + " + chatSamples + " chat); replays "
                + replaySuccesses + "/" + replaysSent + " landed";
    }

    // ------------------------------------------------------- persistence

    /** Delays as stored (oldest-first, for the config int[]). */
    public int[] saveDelays() {
        int[] out = new int[count];
        for (int i = 0; i < count; i++) {
            int idx = (head - count + i + MAX_SAMPLES * 2) % MAX_SAMPLES;
            out[i] = delays[idx];
        }
        return out;
    }

    /** Sources as stored, parallel to {@link #saveDelays()}. */
    public String[] saveSources() {
        String[] out = new String[count];
        for (int i = 0; i < count; i++) {
            int idx = (head - count + i + MAX_SAMPLES * 2) % MAX_SAMPLES;
            out[i] = sources[idx] == null ? "macro" : sources[idx];
        }
        return out;
    }

    /**
     * Rebuild a profile from its saved arrays (the
     * ArmorRepairConfig.loadManualProfile path). Nulls/short arrays are
     * tolerated - a hand-edited config must never crash the game.
     */
    public static ManualProfile load(int[] delays, String[] sources, int ema,
                                     int replaysSent, int replaySuccesses,
                                     int playerSamples, int chatSamples) {
        ManualProfile p = new ManualProfile();
        if (delays != null && sources != null) {
            int n = Math.min(Math.min(delays.length, sources.length), MAX_SAMPLES);
            for (int i = 0; i < n; i++) {
                p.recordSample(delays[i], sources[i]);
            }
        }
        p.emaTicks = ema;
        p.replaysSent = Math.max(0, replaysSent);
        p.replaySuccesses = Math.max(0, replaySuccesses);
        p.playerSamples = Math.max(0, playerSamples);
        p.chatSamples = Math.max(0, chatSamples);
        p.dirty = false;
        return p;
    }
}
