package net.zaminmc.armorrepair.bow;

/**
 * The seam between the pure bow-helper engine ({@link BowHelper}) and the
 * live game - the same split the repair flow uses ({@code GamePort} /
 * {@code HelperLink}): the engine has NO Minecraft imports, every state
 * read comes through here and every action goes out through here. The
 * production implementation lives in {@link BowHandler} (client-thread
 * reads + the helper exe's MBTN for the mouse button); the headless test
 * implements it against the vanilla-mechanics simulator.
 *
 * All reads are called once per client tick from the client thread, in the
 * order the engine's tick() uses them. The mouse actions throw when the
 * helper exe refuses (dead, pre-4.3.0 helper, the Minecraft window not the
 * foreground) - the engine stops automation instead of retrying blindly.
 */
public interface BowPort {

    /** Thrown when the helper exe refuses a mouse action. */
    final class BowActionException extends Exception {
        private static final long serialVersionUID = 1L;

        public BowActionException(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------- reads

    /** False when the whole feature is switched off (/bowhelper off). */
    boolean enabled();

    /** False when the player is gone (dead / disconnected / no world). */
    boolean playerActive();

    /** True while ANY GUI is open - automation never runs behind a screen. */
    boolean screenOpen();

    /** True when the held item is a bow. */
    boolean holdingBow();

    /**
     * The vanilla use-item state: true while the held bow is being drawn
     * (the charge runs). The engine detects draw start/release as the
     * edges of this read - the same edges the vanilla client's
     * use-item lifecycle produces for a physical right-click hold.
     */
    boolean itemInUse();

    /** True while the activation key (default Left Ctrl) is PHYSICALLY held. */
    boolean bowKeyHeld();

    /** True when at least one arrow is anywhere in the inventory. */
    boolean arrowsAvailable();

    /** True when the held bow breaks on the next shot (durability at 1). */
    boolean bowAboutToBreak();

    // ------------------------------------------------------------ actions

    /**
     * Press the REAL right mouse button through the helper exe (SendInput,
     * protocol command MBTN) - the vanilla client then runs its normal
     * use-item path (C08 + the charge) exactly like a physical press.
     *
     * @throws BowActionException when the helper is dead, predates MBTN
     *         (ERR UNKNOWN) or refuses the DOWN (the Minecraft window not
     *         the foreground)
     */
    void mouseRightDown() throws BowActionException;

    /**
     * Release the simulated right button. The helper exe always answers OK
     * for an UP (a held button can never stay stuck), so this is
     * best-effort by design - a failure is logged, never fatal.
     */
    void mouseRightUp();

    // ---------------------------------------------------------- feedback

    /** One engine event for the client-side debug log file. */
    void note(String message);

    /**
     * One minimal colored in-game chat line (the mod's chat policy: only
     * what the player actually needs to see - the recorded duration and
     * helper problems; everything else goes to the debug log).
     */
    void chat(String kind, String message);

    /** Persist Best's stored duration (ms; -1 clears it). */
    void persistBest(long durationMs);

    /** Best's stored duration from the config (-1 when none). */
    long loadBest();

    /** The configured mode: "fresh" or "best". */
    String mode();
}
