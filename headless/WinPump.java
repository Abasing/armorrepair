package net.zaminmc.armorrepair.helper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * THE OS/LWJGL INPUT LAYER - models, at source level, everything between the
 * helper exe's {@code PostMessageW} calls and the vanilla client's
 * {@code Keyboard} events. The simulator used to jump straight from "key
 * pressed" to "vanilla action"; after the external review of the
 * PostMessageW/TranslateMessage interaction this whole layer was written
 * down 1:1 from the shipped sources, so the headless suite exercises the
 * exact mechanics the real Windows client runs:
 *
 * <pre>
 *   helper PostMessageW -> thread message queue (tail append)
 *   -> LWJGL handleMessages:  PeekMessage / <b>TranslateMessage</b> / DispatchMessage
 *   -> lwjglWindowProc -> WindowsDisplay.doHandleMessage
 *   -> WindowsKeyboard.handleKey / handleChar  (retained-event merge)
 *   -> Keyboard.read() (flushRetained) -> Minecraft.runTick routing
 * </pre>
 *
 * Every line below is transcribed from a verified source, cited where it
 * matters (see docs/ENGINEERING_LOG.md "LWJGL 2.9.4 input internals"):
 *
 * - The native pump (src/native/windows/org_lwjgl_opengl_Display.c,
 *   {@code handleMessages}, called by
 *   {@code Java_org_lwjgl_opengl_WindowsDisplay_nUpdate}) runs
 *   {@code PeekMessage(&msg, NULL, 0, 0, PM_REMOVE)} in a loop and calls
 *   {@code TranslateMessage(&msg); DispatchMessage(&msg);} for EVERY
 *   message - no window filter, no message-range filter. TranslateMessage
 *   is also in the import table of the exact {@code lwjgl64.dll} MC 1.8.9
 *   ships (lwjgl-platform 2.9.4-nightly-20150209), next to PeekMessageW and
 *   DispatchMessageW.
 * - TranslateMessage turns a WM_KEYDOWN into a posted WM_CHAR for keys that
 *   map to a character under the CURRENT keyboard state, and posts it to
 *   the queue TAIL. The model uses the neutral state (no shift, no caps,
 *   US layout) - which is exactly why the real helper types with WM_CHAR
 *   only: a synthesized char would follow the player's live modifier
 *   state, an explicit WM_CHAR is deterministic.
 * - WindowsKeyboard (verified in the shipped 2.9.4-nightly bytecode, not
 *   just GitHub master) has a RETAINED-EVENT MERGE:
 *   {@code handleKey} stores the key event as "retained" with
 *   {@code retained_char = 0}; a following {@code handleChar} with no
 *   pending flush MERGES its character into that retained event; the next
 *   {@code handleKey} or {@code read()} flushes it. A key press and its
 *   synthesized WM_CHAR therefore arrive at Minecraft as ONE combined
 *   event (keycode 28 AND char '\r' for Enter) - never as a separate char
 *   event that could type into a text field.
 * - WindowsKeyboard drops duplicate down/up events per virtual key
 *   ({@code virt_key_down_buffer}).
 * - Minecraft 1.8.9 routing (MCP 9.19 decompile): with no screen open,
 *   runTick feeds every event through KeyBinding.onTick and, AFTER the
 *   whole batch, polls the keybinds (hotbar digits, inventory, chat open);
 *   with a screen open ({@code currentScreen.allowUserInput == false} -
 *   every vanilla gameplay screen), the screen itself drains the events
 *   via GuiScreen.handleInput -> handleKeyboardInput ->
 *   keyTyped(char, keyCode); GuiChat sends on keyCode 28/156 and types
 *   everything else through GuiTextField's default case, which filters
 *   with ChatAllowedCharacters.isAllowedCharacter (char >= 32, char != 127,
 *   char != 167).
 *
 * Why this matters for the helper design (the duplicate-character
 * question): the helper's MCHAR types with WM_CHAR ONLY - no WM_KEYDOWN is
 * ever posted for a typed character, so TranslateMessage has nothing to
 * duplicate. The keys the helper DOES press via WM_KEYDOWN (T, E, Enter,
 * ESC, digits) get their synthesized characters absorbed by the
 * retained-event merge into the key event, where vanilla's keycode
 * branches use them for nothing. The rejected alternative - posting
 * WM_KEYDOWN + WM_CHAR per typed character - is modeled by
 * {@link #postKeyedCharRun(String)} and demonstrably doubles every
 * character (the scenario suite asserts the flow's field read-back catches
 * it and nothing reaches the server).
 */
final class WinPump {

    // WinUser.h message ids
    private static final int WM_KEYDOWN = 0x0100;
    private static final int WM_KEYUP = 0x0101;
    private static final int WM_CHAR = 0x0102;

    /** One posted window message (msg, wParam). */
    private static final class Msg {
        final int msg;
        final int wp;

        Msg(int msg, int wp) {
            this.msg = msg;
            this.wp = wp;
        }
    }

    /** The thread message queue: PostMessageW appends to the TAIL. */
    private final ArrayDeque<Msg> queue = new ArrayDeque<Msg>();

    // ---- WindowsKeyboard state (field names from the shipped source) ----
    /** virt_key_down_buffer: per-VK dedup of down/up events. */
    private final byte[] virt_key_down_buffer = new byte[256];
    private boolean has_retained_event;
    private int retained_key_code, retained_state, retained_char;
    /** Events waiting for the client's read(): {keycode, state(1/0), char}. */
    private final List<int[]> event_queue = new ArrayList<int[]>();
    /**
     * Every delivered LWJGL event as "key=&lt;code&gt; down=&lt;1/0&gt;
     * char=&lt;decimal&gt;" - the fidelity assertions run over this.
     */
    final List<String> rawEvents = new ArrayList<String>();

    private final SimGame game;

    WinPump(SimGame game) {
        this.game = game;
    }

    // ------------------------------------------------ what the helper posts

    /**
     * MKEY: a WM_KEYDOWN / WM_KEYUP pair. The real helper holds the key
     * ~18 ms - at least one Minecraft frame runs between the two posts, so
     * each half is its own pump+read cycle here too.
     */
    void postKey(int vk) {
        post(WM_KEYDOWN, vk);
        tick();
        post(WM_KEYUP, vk);
        tick();
    }

    /**
     * v4.4.4 MCHORD: hold <modVk> down, tap <keyVk>, release <modVk>. The
     * messages queue in order - the modifier's WM_KEYDOWN is pumped (its
     * keyboard state goes down) BEFORE the key press drains, and the
     * modifier's WM_KEYUP comes after the key's WM_KEYUP, so the keybind
     * poll that reads the press sees the modifier held - the modeled twin
     * of the real chord's timing (the helper releases the modifier ~40 ms
     * after the key so the client tick drains the press while Ctrl is
     * still logically down).
     */
    void postChord(int modVk, int keyVk) {
        post(WM_KEYDOWN, modVk);
        tick();
        post(WM_KEYDOWN, keyVk);
        tick();
        post(WM_KEYUP, keyVk);
        tick();
        post(WM_KEYUP, modVk);
        tick();
    }

    /** MCHAR: one WM_CHAR per character, then a frame consumes the batch. */
    void postCharRun(String text) {
        for (int i = 0; i < text.length(); i++) {
            post(WM_CHAR, text.charAt(i));
        }
        tick();
    }

    /**
     * v4.6.0 MBTN: a SendInput mouse button event. Buttons do NOT ride the
     * keyboard message queue - the OS delivers them straight to the window
     * under the cursor and LWJGL's WindowsDisplay mouse handling updates
     * the Mouse state immediately (no TranslateMessage, no retained-event
     * merge, nothing to dedup at this layer; the game's own repeated
     * down/up dedup happens in {@link SimGame#mouseButtonEvent}). The event
     * is applied at once - SendInput is not queued behind a frame.
     */
    void postMouseButton(int button, boolean down) {
        game.mouseButtonEvent(button, down);
    }

    /**
     * THE REJECTED DESIGN (fault injection): WM_KEYDOWN + WM_CHAR +
     * WM_KEYUP per typed character. TranslateMessage synthesizes an extra
     * WM_CHAR for every KEYDOWN; the synthesized char merges into the key
     * event (which types through GuiTextField's default case) and the
     * explicit char lands as a standalone event (which types through
     * keyTyped(char, 0)) - every character is typed TWICE.
     */
    void postKeyedCharRun(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            int vk = charToVk(c);
            if (vk < 0) {
                post(WM_CHAR, c);   // no VK on this layout: char only
                continue;
            }
            post(WM_KEYDOWN, vk);
            tick();
            post(WM_CHAR, c);
            tick();
            post(WM_KEYUP, vk);
            tick();
        }
    }

    private void post(int msg, int wp) {
        queue.add(new Msg(msg, wp));
    }

    /**
     * Test hook: a bare WM_KEYDOWN with no KEYUP - what Windows
     * auto-repeat does while a key is held. WindowsKeyboard's per-VK dedup
     * drops the repeated key event itself, but TranslateMessage still
     * synthesizes a WM_CHAR per repeat, which lands as a STANDALONE char
     * event (nothing is retained after the previous frame's flush) -
     * exactly why holding a key inside the chat keeps typing while the
     * game never sees a second key press.
     */
    void postRepeatKeyDown(int vk) {
        post(WM_KEYDOWN, vk);
        tick();
    }

    /**
     * Test hook: hold a key across frames with auto-repeat firing - one
     * WM_KEYDOWN, {@code repeats} bare repeated WM_KEYDOWNs (still held),
     * then the WM_KEYUP. Only the FIRST key event survives the per-VK
     * dedup; every repeat's synthesized WM_CHAR lands standalone.
     */
    void postHeldKey(int vk, int repeats) {
        post(WM_KEYDOWN, vk);
        tick();
        for (int i = 0; i < repeats; i++) {
            postRepeatKeyDown(vk);
        }
        post(WM_KEYUP, vk);
        tick();
    }

    // -------------------------------------------------------- one MC frame

    /**
     * One Minecraft frame: LWJGL's handleMessages drains the queue, the
     * client reads the Keyboard queue (flushRetained + copy), routes the
     * batch, and - with no screen open - polls the keybinds after the batch
     * (Minecraft.runTick's exact order).
     */
    void tick() {
        boolean screenOpenAtFrameStart = game.screen != SimGame.SCREEN_NONE;
        pump();
        deliver(screenOpenAtFrameStart);
        if (!screenOpenAtFrameStart) {
            game.applyDeferredKeybinds();
        }
    }

    /**
     * LWJGL handleMessages: PeekMessage(&msg, NULL, 0, 0, PM_REMOVE) loop
     * with TranslateMessage(&msg); DispatchMessage(&msg); - TranslateMessage
     * runs BEFORE DispatchMessage and posts the synthesized WM_CHAR to the
     * queue TAIL, so it is dispatched right after (and merges into) the key
     * event, indistinguishable from a physical key press.
     */
    private void pump() {
        while (!queue.isEmpty()) {
            Msg m = queue.poll();
            if (m.msg == WM_KEYDOWN) {
                int ch = translate(m.wp);
                if (ch != 0) {
                    queue.add(new Msg(WM_CHAR, ch));   // posted to the TAIL
                }
            }
            if (m.msg == WM_KEYDOWN || m.msg == WM_KEYUP) {
                kbHandleKey(m.wp, m.msg == WM_KEYDOWN);
            } else if (m.msg == WM_CHAR) {
                kbHandleChar(m.wp);
            }
        }
    }

    // ------------------------------------------- WindowsKeyboard, verbatim

    /**
     * WindowsKeyboard.handleKey: per-VK down/up dedup, then flushRetained,
     * then the key event becomes the retained event with char 0. (The
     * real code maps the VK through WindowsKeycodes.mapVirtualKeyToLWJGLCode
     * - WinKeys.unmap is that table - and updates key_down_buffer, which no
     * modeled consumer reads.)
     */
    private void kbHandleKey(int vk, boolean down) {
        int lwjgl = WinKeys.unmap(vk);
        if (lwjgl < 0) {
            game.events.add("UNMAPPED VK 0x" + Integer.toHexString(vk));
            return;
        }
        int state = down ? 1 : 0;
        if (state == virt_key_down_buffer[vk]) {
            return;   // duplicate down/up for this VK - dropped
        }
        flushRetained();
        has_retained_event = true;
        retained_key_code = lwjgl;
        retained_state = state;
        retained_char = 0;
        virt_key_down_buffer[vk] = (byte) state;
        // v4.4.4: the modifier state the vanilla client reads via
        // GuiScreen.isCtrlKeyDown() (Keyboard.isKeyDown) - keep it in sync
        if (vk == 0xA2 || vk == 0xA3) {
            game.ctrlDown = down;
        }
    }

    /**
     * WindowsKeyboard.handleChar: a char with no pending key event becomes
     * its own event (keycode 0 - this is what types MCHAR text); a char
     * while a key event is retained MERGES into it (this is what absorbs
     * every TranslateMessage-synthesized character).
     */
    private void kbHandleChar(int ch) {
        if (has_retained_event && retained_char != 0) {
            flushRetained();
        }
        if (!has_retained_event) {
            event_queue.add(new int[]{0, 1, ch});
        } else {
            retained_char = ch;
        }
    }

    private void flushRetained() {
        if (has_retained_event) {
            event_queue.add(new int[]{retained_key_code, retained_state, retained_char});
            has_retained_event = false;
        }
    }

    /**
     * Keyboard.read() + the client's routing: flushRetained, then hand the
     * batch to the game. With a screen open the screen drains the events
     * itself (GuiScreen.handleInput); in-game, runTick records keybind
     * ticks per event and polls the keybinds only after the whole batch.
     */
    private void deliver(boolean screenOpenAtFrameStart) {
        flushRetained();
        if (event_queue.isEmpty()) {
            return;
        }
        List<int[]> batch = new ArrayList<int[]>(event_queue);
        event_queue.clear();
        for (int[] ev : batch) {
            rawEvents.add("key=" + ev[0] + " down=" + ev[1] + " char=" + ev[2]);
            game.lwjglEvent(ev[0], ev[1] == 1, ev[2], screenOpenAtFrameStart);
        }
    }

    // ------------------------------------------------ TranslateMessage model

    /**
     * What TranslateMessage produces for a virtual key under the NEUTRAL
     * keyboard state (no shift, no caps lock, US layout): the character
     * itself, or 0 when the key produces no character. Only the VKs the
     * flow can ever press are covered (letters, digits, space, Enter, ESC
     * and the US punctuation keys - the naive-typing fault injection uses
     * them too).
     */
    private static int translate(int vk) {
        if (vk >= 0x41 && vk <= 0x5A) return 'a' + (vk - 0x41);   // A..Z -> a..z
        if (vk >= 0x30 && vk <= 0x39) return '0' + (vk - 0x30);   // digits
        if (vk == 0x20) return ' ';
        if (vk == 0x0D) return '\r';
        if (vk == 0x1B) return 0x1B;
        if (vk == 0x09) return '\t';   // TAB (the v4.2.0 macro key): WM_CHAR 0x09, merged away
        if (vk == 0xBA) return ';';
        if (vk == 0xBB) return '=';
        if (vk == 0xBC) return ',';
        if (vk == 0xBD) return '-';
        if (vk == 0xBE) return '.';
        if (vk == 0xBF) return '/';
        if (vk == 0xC0) return '`';
        if (vk == 0xDB) return '[';
        if (vk == 0xDC) return '\\';
        if (vk == 0xDD) return ']';
        if (vk == 0xDE) return '\'';
        return 0;
    }

    /** The reverse of translate() - what VK the naive design would press. */
    private static int charToVk(char c) {
        if (c >= 'a' && c <= 'z') return 0x41 + (c - 'a');
        if (c >= 'A' && c <= 'Z') return 0x41 + (c - 'A');
        if (c >= '0' && c <= '9') return 0x30 + (c - '0');
        if (c == ' ') return 0x20;
        if (c == '/') return 0xBF;
        return -1;   // not on this model's layout
    }
}
