package net.zaminmc.armorrepair.helper;

/**
 * Click/key safety for the exe repair flow (v4.0.0, config key
 * {@code guardInput}).
 *
 * While a native flow has ITS inventory screen open ({@link GuardedScreens}),
 * the player's own keys and clicks on that screen are swallowed - an
 * accidental click or a stray key can never drop or relocate items mid-flow.
 * The flow's own input is let through: before the helper posts a key, the
 * flow "announces" it here, and the guarded screen consumes exactly that
 * announcement when the input arrives (a short validity window keeps a
 * stale announcement from opening a hole). Since v4.2.0 the command is
 * sent with one macro key press while NO screen is open - no screen, no
 * guard needed, and the typed-character machinery is gone.
 *
 * Announcing instead of filtering by content is what makes it safe: a digit
 * key posted by the helper and the same digit pressed by the player are
 * identical at event level - only the announcement tells them apart.
 *
 * Thread model: announcements come from the ArmorRepair-Native executor,
 * consumption runs on the client thread inside keyTyped(). Both go through
 * the same lock - the traffic is a handful of events per flow.
 */
public final class InputGuard {

    /** Validity window for an announcement (the posted key lands within ms). */
    private static final long EXPECT_WINDOW_MS = 800;

    private static final Object LOCK = new Object();

    // ---- flow lifecycle ---------------------------------------------------

    private static boolean active;

    /** True while a native flow wants its input guarded. */
    public static boolean isActive() {
        synchronized (LOCK) {
            return active;
        }
    }

    /** Called when the native flow starts. */
    public static void begin() {
        synchronized (LOCK) {
            active = true;
            expectedKey = -1;
            sentCommand = null;
        }
    }

    /** Called when the native flow ends (every exit path). */
    public static void end() {
        synchronized (LOCK) {
            active = false;
            expectedKey = -1;
        }
    }

    // ---- single expected key (the hotbar digit over the armor slot) ------

    private static int expectedKey = -1;        // LWJGL keycode
    private static long expectedKeyDeadline;

    /** Announce the next key the flow is about to post (LWJGL keycode). */
    public static void expectKey(int lwjglKey) {
        synchronized (LOCK) {
            expectedKey = lwjglKey;
            expectedKeyDeadline = now() + EXPECT_WINDOW_MS;
        }
    }

    /**
     * True when this key is the announced one (and the announcement is still
     * fresh); consumes the announcement either way.
     */
    public static boolean consumeKey(int lwjglKey) {
        synchronized (LOCK) {
            boolean ok = active && expectedKey == lwjglKey && now() < expectedKeyDeadline;
            if (expectedKey == lwjglKey) expectedKey = -1;
            return ok;
        }
    }

    // ---- send verification -------------------------------------------------

    private static String sentCommand;

    /** The flow notes the command it verified and sent (for fast feedback). */
    public static void noteSentCommand(String command) {
        synchronized (LOCK) {
            sentCommand = command;
        }
    }

    /** The command noted by {@link #noteSentCommand}, or null. */
    public static String sentCommand() {
        synchronized (LOCK) {
            return sentCommand;
        }
    }

    private static long now() {
        return System.currentTimeMillis();
    }

    private InputGuard() {
    }
}
