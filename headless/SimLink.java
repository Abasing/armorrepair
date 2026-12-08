package net.zaminmc.armorrepair.helper;

import java.util.ArrayList;
import java.util.List;

/**
 * THE FAKE EXE - the headless twin of the ArmorRepairHelper. Implements
 * {@link HelperLink}: every command the REAL flow engine sends is applied
 * to the {@link SimGame} through the {@link WinPump} with the same OS-level
 * semantics the real exe has (a key press is a WM_KEYDOWN/WM_KEYUP pair
 * posted into the window's message queue and pumped through the LWJGL
 * loop - TranslateMessage included; a hover is a SendInput move that
 * relocates the cursor), and is recorded for the assertions.
 * Since v4.2.0 the flow only ever PRESSES keys (the macro key sends the
 * command) - typing is gone from the seam. The exe protocol keeps MCHAR
 * and {@link WinPump} still models it (the pinned duplicate-character
 * verdict lives in the pump-level assertions of HeadlessTest).
 *
 * Fault injection knobs (all default off):
 *   - hoverDriftX/Y: every hover lands offset by this many pixels - the v3
 *     coordinate-drift regression
 *   - failAfterCommands: the link starts throwing like a dead helper after
 *     N commands (the mid-flow helper-death rollback path)
 */
final class SimLink implements HelperLink {

    final SimGame game;
    /** The OS/LWJGL input layer the fake exe posts into. */
    final WinPump pump;
    /** Screen-pixel offset applied to every hover target (fault injection). */
    int hoverDriftX = 0, hoverDriftY = 0;
    /** v4.2.1 fault: the first N hover commands answer exactly like the
     *  live 4.2.0-17 helper ("ERR MOVE <target> 960 591" - the cursor
     *  still parked at its pre-move position; the false readback race).
     *  The flow must re-aim and retry instead of dying on the first
     *  refusal (two live CATASTROPHICs came from rollbacks hitting a
     *  refusal). */
    int failFirstHovers = 0;
    /** 0 = never fail; otherwise throw Failure once this many commands ran. */
    int failAfterCommands = 0;
    /** When set, WINRECT reports these numbers instead of the healthy
     * geometry (fault injection: the live 4.1.0 garbage-rect run). */
    int[] winRectOverride = null;

    private int commandCount;
    private boolean failed;           // latched after failAfterCommands fired
    private boolean retired;          // true once a died helper was restarted
    private int savedCursorX, savedCursorY;
    private boolean hasSavedCursor;
    private int hoverFailuresLeft;    // counts hover commands for failFirstHovers
    /** Every command the flow sent, in order ("key 0x45", "hover 214 141", ...). */
    final List<String> sent = new ArrayList<String>();

    SimLink(SimGame game) {
        this.game = game;
        this.pump = new WinPump(game);
    }

    private void gate() throws Failure {
        if (retired) return;   // the restarted helper is healthy for good
        if (failAfterCommands > 0 && commandCount >= failAfterCommands && !failed) {
            failed = true;   // latches once - ensureAlive() "restarts" the helper
        }
        if (failed) {
            throw new Failure("simulated helper death after " + commandCount + " commands");
        }
    }

    @Override
    public String ensureAlive() {
        if (onEnsureAlive != null) {
            onEnsureAlive.run();
        }
        if (failed) {
            failed = false;      // a restart revives the simulated helper...
            retired = true;      // ...and it stays healthy (one death per test)
            commandCount = 0;
            return null;
        }
        return null;
    }

    @Override
    public boolean isAlive() {
        return !failed;
    }

    @Override
    public void key(int vk) throws Failure {
        gate();
        commandCount++;
        sent.add("key 0x" + Integer.toHexString(vk));
        pump.postKey(vk);   // MKEY: WM_KEYDOWN + WM_KEYUP, ~18 ms apart
    }

    /** Fault knob: false models a helper that predates protocol 4.2.0 -
     *  chord() answers false (ERR UNKNOWN) and the flow must fall back to
     *  per-item taps. */
    boolean chordSupported = true;

    @Override
    public boolean chord(int modVk, int keyVk) throws Failure {
        gate();
        commandCount++;
        if (!chordSupported) {
            sent.add("chord 0x" + Integer.toHexString(modVk) + " 0x"
                    + Integer.toHexString(keyVk) + " -> ERR UNKNOWN");
            return false;   // the old helper does not know MCHORD
        }
        sent.add("chord 0x" + Integer.toHexString(modVk) + " 0x"
                + Integer.toHexString(keyVk));
        pump.postChord(modVk, keyVk);
        return true;
    }

    @Override
    public int[] hover(int screenX, int screenY) throws Failure {
        gate();
        commandCount++;
        sent.add("hover " + screenX + " " + screenY + (hoverDriftX != 0 || hoverDriftY != 0
                ? " (+" + hoverDriftX + ",+" + hoverDriftY + " drift)" : ""));
        // the real helper's SendInput layer refuses targets off the virtual
        // desktop (hoverScreenAbsolute) - model the same refusal so garbage
        // geometry fails here exactly like it did in the live 4.1.0 run
        if (screenX < SimGame.DESK_X || screenY < SimGame.DESK_Y
                || screenX >= SimGame.DESK_X + SimGame.DESK_W
                || screenY >= SimGame.DESK_Y + SimGame.DESK_H) {
            throw new Failure("helper refused 'MHOVER " + screenX + " " + screenY
                    + "': ERR SEND");
        }
        hoverFailuresLeft++;
        if (failFirstHovers > 0 && hoverFailuresLeft <= failFirstHovers) {
            // the exact shape of the live 4.2.0-17 refusal: the cursor is
            // still parked at its pre-move position (960,591)
            throw new Failure("helper refused 'MHOVER " + screenX + " " + screenY
                    + "': ERR MOVE " + screenX + " " + screenY + " 960 591");
        }
        game.cursorX = screenX + hoverDriftX;
        game.cursorY = screenY + hoverDriftY;
        // the real helper answers "OK <ax> <ay> <px> <py>" (the post-move
        // GetCursorPos/GetPhysicalCursorPos readback) and refuses the move
        // when the cursor did not arrive (ERR MOVE); the simulator's cursor
        // always lands exactly where it was sent, drift included
        return new int[]{game.cursorX, game.cursorY, game.cursorX, game.cursorY};
    }

    @Override
    public int[] winRect() throws Failure {
        gate();
        commandCount++;
        if (winRectOverride != null) {
            // the fault injection carries 5 fields; pad the virtual-desktop
            // fields (protocol 4.1.0) so the shape matches the real helper
            int[] o = winRectOverride;
            return new int[]{o[0], o[1], o[2], o[3], o[4],
                    SimGame.DESK_X, SimGame.DESK_Y, SimGame.DESK_W, SimGame.DESK_H};
        }
        return new int[]{SimGame.WIN_X, SimGame.WIN_Y, SimGame.WIN_W, SimGame.WIN_H, 0,
                SimGame.DESK_X, SimGame.DESK_Y, SimGame.DESK_W, SimGame.DESK_H};
    }

    @Override
    public void saveCursor() throws Failure {
        gate();
        commandCount++;
        sent.add("saveCursor");
        savedCursorX = game.cursorX;
        savedCursorY = game.cursorY;
        hasSavedCursor = true;
    }

    @Override
    public void restoreCursor() throws Failure {
        if (failed && !hasSavedCursor) {
            return;   // nothing to restore, dead helper
        }
        gate();
        commandCount++;
        sent.add("restoreCursor");
        if (hasSavedCursor) {
            game.cursorX = savedCursorX;
            game.cursorY = savedCursorY;
        }
    }

    /** Fault knob: models a helper that predates protocol 4.3.0 - every
     *  mouseButton() answers like ERR UNKNOWN and the flow must fall back. */
    boolean mouseButtonSupported = true;
    /** Fault knob: true models the user alt-tabbed away - every DOWN is
     *  refused like ERR FOCUS (the UP always succeeds, never stuck). */
    boolean mouseFocusRefused = false;
    /** Test hook: runs at every ensureAlive() - the deterministic moment a
     *  restarted helper is back (the rollback's restart). Scenarios use it
     *  to inject state exactly between the failure and the recovery. */
    Runnable onEnsureAlive = null;

    @Override
    public void mouseButton(int button, boolean down) throws Failure {
        gate();
        commandCount++;
        if (!mouseButtonSupported) {
            sent.add("mouseButton " + button + " " + (down ? "down" : "up")
                    + " -> ERR UNKNOWN");
            throw new Failure("helper refused 'MBTN': ERR UNKNOWN");
        }
        if (down && mouseFocusRefused) {
            sent.add("mouseButton " + button + " down -> ERR FOCUS");
            throw new Failure("helper refused 'MBTN': ERR FOCUS (the Minecraft"
                    + " window is not the foreground window)");
        }
        sent.add("mouseButton " + button + " " + (down ? "down" : "up"));
        pump.postMouseButton(button, down);
    }
}
