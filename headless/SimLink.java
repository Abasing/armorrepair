package net.zaminmc.armorrepair.helper;

import java.util.ArrayList;
import java.util.List;

/**
 * THE FAKE EXE - the headless twin of the ArmorRepairHelper. Implements
 * {@link HelperLink}: every command the REAL flow engine sends is applied
 * to the {@link SimGame} through the {@link WinPump} with the same OS-level
 * semantics the real exe has (a key press is a WM_KEYDOWN/WM_KEYUP pair
 * posted into the window's message queue and pumped through the LWJGL
 * loop - TranslateMessage included; typed text is a run of WM_CHAR
 * messages, exactly the real MCHAR; a hover is a SendInput move that
 * relocates the cursor), and is recorded for the assertions.
 *
 * Fault injection knobs (all default off):
 *   - hoverDriftX/Y: every hover lands offset by this many pixels - the v3
 *     coordinate-drift regression
 *   - failAfterCommands: the link starts throwing like a dead helper after
 *     N commands (the mid-flow helper-death rollback path)
 *   - dropFirstTypedChar: the first typed character is lost (the read-back
 *     must catch it and NOTHING may reach the server)
 *   - typeAsKeyedCharRun: type each character as WM_KEYDOWN + WM_CHAR
 *     instead of WM_CHAR only - the REJECTED input design, which
 *     TranslateMessage demonstrably doubles (the read-back must catch it
 *     and NOTHING may reach the server)
 */
final class SimLink implements HelperLink {

    final SimGame game;
    /** The OS/LWJGL input layer the fake exe posts into. */
    final WinPump pump;
    /** Screen-pixel offset applied to every hover target (fault injection). */
    int hoverDriftX = 0, hoverDriftY = 0;
    /** 0 = never fail; otherwise throw Failure once this many commands ran. */
    int failAfterCommands = 0;
    /** Drop the first typed character (fault injection). */
    boolean dropFirstTypedChar = false;
    /** Type as WM_KEYDOWN+WM_CHAR per character - the REJECTED design. */
    boolean typeAsKeyedCharRun = false;
    /** When set, WINRECT reports these numbers instead of the healthy
     * geometry (fault injection: the live 4.1.0 garbage-rect run). */
    int[] winRectOverride = null;

    private int commandCount;
    private boolean failed;           // latched after failAfterCommands fired
    private boolean retired;          // true once a died helper was restarted
    private int savedCursorX, savedCursorY;
    private boolean hasSavedCursor;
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

    @Override
    public void hover(int screenX, int screenY) throws Failure {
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
        game.cursorX = screenX + hoverDriftX;
        game.cursorY = screenY + hoverDriftY;
    }

    @Override
    public void type(String text) throws Failure {
        gate();
        commandCount++;
        sent.add("type \"" + text + "\"" + (dropFirstTypedChar ? " (first char dropped)" : "")
                + (typeAsKeyedCharRun ? " (as WM_KEYDOWN+WM_CHAR - the rejected design)" : ""));
        String t = text;
        if (dropFirstTypedChar && t.length() > 0) {
            t = t.substring(1);
            dropFirstTypedChar = false;   // one-shot
        }
        if (typeAsKeyedCharRun) {
            pump.postKeyedCharRun(t);   // fault injection: doubles every char
        } else {
            pump.postCharRun(t);        // MCHAR: one WM_CHAR per character
        }
    }

    @Override
    public void pressEnter() throws Failure {
        gate();
        commandCount++;
        sent.add("enter");
        pump.postKey(0x0D);   // VK_RETURN
    }

    @Override
    public int[] winRect() throws Failure {
        gate();
        commandCount++;
        if (winRectOverride != null) return winRectOverride.clone();
        return new int[]{SimGame.WIN_X, SimGame.WIN_Y, SimGame.WIN_W, SimGame.WIN_H, 0};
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
}
