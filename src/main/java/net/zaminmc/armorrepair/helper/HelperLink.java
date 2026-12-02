package net.zaminmc.armorrepair.helper;

/**
 * The seam between the pure exe-flow engine ({@link NativeFlow}) and the
 * external ArmorRepairHelper exe. Everything the flow DOES to the game goes
 * through here as REAL input the exe posts at the OS level - the flow never
 * sends a packet, opens a screen or moves the cursor itself.
 *
 * The production implementation ({@link BridgeLink}) talks the line protocol
 * over the helper process's stdin/stdout; the headless test implements this
 * with a simulator that applies the same actions to a faithful model of the
 * vanilla mechanics (and records them for the assertions).
 */
public interface HelperLink {

    /** One failure type for every transport problem (dead helper, refusal). */
    final class Failure extends Exception {
        private static final long serialVersionUID = 1L;

        public Failure(String message) {
            super(message);
        }

        public Failure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Make sure a healthy helper is running (starts or restarts it).
     *
     * @return an error description, or null when the helper is up
     */
    String ensureAlive();

    /** True when the helper is running and answering. */
    boolean isAlive();

    /** Tap a Windows virtual key (down, ~18 ms, up). */
    void key(int vk) throws Failure;

    /**
     * Move the cursor onto a slot with a REAL input event (SendInput
     * absolute move); the coordinates are SCREEN coordinates.
     */
    void hover(int screenX, int screenY) throws Failure;

    /** Type literal text into whatever the client is showing (WM_CHAR). */
    void type(String text) throws Failure;

    /** Press the Enter key. */
    void pressEnter() throws Failure;

    /**
     * @return {x, y, w, h, minimized} of the Minecraft window's client area
     *         (x/y are its SCREEN position).
     */
    int[] winRect() throws Failure;

    /** Save the player's cursor position (once per repair flow). */
    void saveCursor() throws Failure;

    /** Restore the cursor position saved by {@link #saveCursor()}. */
    void restoreCursor() throws Failure;
}
