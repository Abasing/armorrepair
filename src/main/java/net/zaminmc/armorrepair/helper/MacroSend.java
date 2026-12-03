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
 * nothing is confirmed and the flow aborts cleanly. Same safety property
 * the old typed-field read-back had, one level up: a corrupted or missing
 * send is never mistaken for a success.
 *
 * This class must stay free of Minecraft imports: the flow engine and the
 * headless test run without the game on the classpath.
 */
public final class MacroSend {

    private static String command;
    private static long stampMs = -1L;

    private MacroSend() {
    }

    /**
     * Record one macro send (called on the client thread by the handler's
     * tick drain, right after the C01 went out).
     */
    public static synchronized void record(String sentCommand) {
        command = sentCommand;
        stampMs = System.currentTimeMillis();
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
}
