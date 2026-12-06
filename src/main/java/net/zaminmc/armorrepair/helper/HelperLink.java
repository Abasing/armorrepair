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
     * v4.4.4: hold {@code modVk} down, tap {@code keyVk}, release
     * {@code modVk} - the vanilla Ctrl+Q whole-stack drop as ONE real
     * input chord (the modifier stays down past the key's release so the
     * client tick that drains the press reads it as held). Requires
     * helper 4.2.0+ (protocol command MCHORD).
     *
     * @return false when the helper predates MCHORD (it answers
     *         {@code ERR UNKNOWN}; memoized) - the caller falls back to
     *         tapping the key once per item, which works with every
     *         helper version
     */
    boolean chord(int modVk, int keyVk) throws Failure;

    /**
     * Move the cursor onto a slot with a REAL input event (SendInput
     * absolute move); the coordinates are SCREEN coordinates.
     *
     * @return the helper's post-move cursor readback
     *         {@code {actualX, actualY, physicalX, physicalY}} - the helper
     *         itself verifies the arrival (v4.1.0) and answers
     *         {@code ERR MOVE} when the physical cursor did not reach the
     *         requested point, which surfaces as a {@link Failure}
     * @since helper 4.1.0
     */
    int[] hover(int screenX, int screenY) throws Failure;

    /**
     * @return {x, y, w, h, minimized, vx, vy, vw, vh} of the Minecraft
     *         window's client area (x/y are its SCREEN position; vx/vy/vw/vh
     *         are the virtual desktop metrics in the same awareness space,
     *         all -1 when the helper predates protocol 4.1.0).
     * @since helper 4.1.0 for the virtual-desktop fields
     */
    int[] winRect() throws Failure;

    /** Save the player's cursor position (once per repair flow). */
    void saveCursor() throws Failure;

    /** Restore the cursor position saved by {@link #saveCursor()}. */
    void restoreCursor() throws Failure;
}
