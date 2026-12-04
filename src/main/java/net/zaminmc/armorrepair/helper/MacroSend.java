package net.zaminmc.armorrepair.helper;

/**
 * The "the macro key press sent the command" marker - the exe flow's
 * verification surface for the v4.2.0 macro step (the replacement of the
 * chat-typing field read-back).
 *
 * The chain: {@code NativeFlow} taps the repair macro key through the exe
 * (one real WM_KEYDOWN/WM_KEYUP pair); the vanilla runTick keyboard path
 * ticks the keybind; the handler's client-tick drain
 * ({@code RepairMacro.consumeAndSend}) sends {@code cfg.command} exactly
 * like a chat Enter would and records the send here. The flow polls
 * {@link #arrivedAfter} for a send of EXACTLY its expected command - if
 * the press never lands (wrong binding, unmappable key, a screen that
 * swallowed the press, a mid-flow config reload that changed the command)
 * nothing is confirmed and the flow falls back / aborts. Same safety
 * property the old typed-field read-back had, one level up: a corrupted
 * or missing send is never mistaken for a success.
 *
 * v4.2.1 additions (the live 4.2.0-17 run: 15/15 flows died at the macro
 * step with "no send recorded" and NO way to tell WHICH stage ate the
 * press):
 *   - {@link #notePressTicked} / {@link #notePressSwallowed} let the drain
 *     record what it saw, so the flow's abort message names the exact
 *     stage (0 ticks = the posted key never reached the keybind; ticks
 *     but swallowed = a screen ate the send);
 *   - {@link #noteDirectSend} + {@link #isPressSendSuppressed} close the
 *     double-send race of the new direct-mirror fallback: for a short
 *     bounded window after the fallback sent, the drain still CONSUMES
 *     keybind presses but does not send (a press that finally ticks after
 *     the fallback must not produce a second C01).
 *
 * This class must stay free of Minecraft imports: the flow engine and the
 * headless test run without the game on the classpath.
 */
public final class MacroSend {

    private static String command;
    private static long stampMs = -1L;
    /** How the last send happened: "macro-press" (the keybind ticked) or
     *  "direct-mirror" (the v4.2.1 fallback). For the diagnostics. */
    private static String lastSendMode;

    /** Keybind presses the drain saw since the process started. */
    private static int pressTickedCount;
    /** Ticked presses that were swallowed by an open screen. */
    private static int pressSwallowedCount;
    private static long lastPressSwallowedMs = -1L;
    private static String lastSwallowedByScreen = "?";

    /** Until when (epoch ms) the drain must not send after a direct send. */
    private static long suppressPressSendUntilMs = -1L;

    private MacroSend() {
    }

    /**
     * Record one macro send (called on the client thread by the handler's
     * tick drain, right after the C01 went out).
     */
    public static synchronized void record(String sentCommand) {
        record(sentCommand, "macro-press");
    }

    /**
     * Record one macro send with the path that produced it - the marker
     * contract is unchanged (exact command + timestamp); the mode is only
     * diagnostics.
     */
    public static synchronized void record(String sentCommand, String sendMode) {
        command = sentCommand;
        stampMs = System.currentTimeMillis();
        lastSendMode = sendMode;
    }

    /**
     * True when a send of EXACTLY {@code expectedCommand} was recorded at
     * or after {@code fromMs}. The exact-string match is the packet-level
     * safety net: a command that changed under the flow (config reload) is
     * never confirmed.
     */
    public static synchronized boolean arrivedAfter(long fromMs, String expectedCommand) {
        return stampMs >= fromMs && expectedCommand != null
                && expectedCommand.equals(command);
    }

    /** The last recorded command, for abort diagnostics. */
    public static synchronized String lastRecordedCommand() {
        return command;
    }

    /**
     * The command recorded at or after {@code fromMs}, or null when nothing
     * was recorded in the window. The flow uses it to tell "nothing was
     * sent at all" (the direct-mirror fallback may fire) apart from "a send
     * already went out" (foreign or changed command - never confirmed,
     * never fallback - the exact-string contract).
     */
    public static synchronized String sendSince(long fromMs) {
        return stampMs >= fromMs ? command : null;
    }

    /** How the last send happened ("macro-press" / "direct-mirror"). */
    public static synchronized String lastSendMode() {
        return lastSendMode;
    }

    /** The drain saw a keybind press tick (a real isPressed burst). */
    public static synchronized void notePressTicked() {
        pressTickedCount++;
    }

    /** A ticked press was swallowed by an open screen (never sent). */
    public static synchronized void notePressSwallowed(String screenName) {
        pressSwallowedCount++;
        lastPressSwallowedMs = System.currentTimeMillis();
        lastSwallowedByScreen = screenName != null ? screenName : "?";
    }

    /**
     * The direct-mirror fallback just sent the command: for a short
     * bounded window the drain must only CONSUME presses, never send (a
     * keybind press that finally ticks after the fallback went out must
     * not double-send the C01). The window only has to cover the tick
     * boundary the fallback call raced with (a press event that lands in
     * the keyboard loop of the same or the next tick) - a few hundred ms;
     * it is not a gameplay mute and a stale window must never reach into
     * the next scenario/flow.
     */
    public static synchronized void noteDirectSend() {
        suppressPressSendUntilMs = System.currentTimeMillis() + 600;
    }

    /** True while the drain must only consume presses, not send. */
    public static synchronized boolean isPressSendSuppressed() {
        return System.currentTimeMillis() < suppressPressSendUntilMs;
    }

    /**
     * Drop an active suppression window - called when a NEW flow's macro
     * step starts (before its own press): the window only exists to
     * protect ONE fallback send from straggler presses, and a stale window
     * must never swallow the next flow's legitimate keybind send.
     */
    public static synchronized void clearSuppression() {
        suppressPressSendUntilMs = -1L;
    }

    /**
     * One-line explanation of what the drain saw between {@code fromMs}
     * and now, for the flow's abort message - names the exact stage that
     * ate the press so the next field log is self-explaining.
     */
    public static synchronized String describeWindow(long fromMs) {
        StringBuilder sb = new StringBuilder("macro diagnostics: ");
        sb.append(pressTickedCount).append(" keybind press(es) seen since the flow"
                + " started, ");
        sb.append(pressSwallowedCount).append(" swallowed by an open screen");
        if (pressSwallowedCount > 0) {
            sb.append(" (last by \"").append(lastSwallowedByScreen).append("\")");
        }
        if (lastRecordedCommand() != null && stampMs >= 0) {
            sb.append("; last send ever recorded: \"").append(command)
              .append("\" (").append(lastSendMode).append(")");
        }
        return sb.toString();
    }
}
