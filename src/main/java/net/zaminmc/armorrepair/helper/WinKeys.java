package net.zaminmc.armorrepair.helper;

import java.lang.reflect.Field;

import org.lwjgl.input.Keyboard;

/**
 * Maps LWJGL2 key codes (DirectInput/AT Set 1 scancodes, what
 * {@code KeyBinding.getKeyCode()} returns in 1.8.9) to the Windows virtual
 * key codes the ArmorRepairHelper exe posts.
 *
 * LWJGL2 maps a posted WM_KEYDOWN back to an LWJGL keycode from the VIRTUAL
 * KEY (wParam) - WindowsKeycodes.mapVirtualKeyToLWJGLCode is a pure VK->KEY
 * switch (verified against the shipped LWJGL 2.9.4 WindowsDisplay /
 * WindowsKeycodes / WindowsKeyboard sources); the lParam scancode the helper
 * derives with MapVirtualKeyW only feeds the L/R disambiguation and keeps
 * the message identical to physical input. A mapped key therefore survives
 * the round trip and reaches the vanilla client as if the physical key had
 * been pressed.
 *
 * Mouse-bound keybinds have a negative keyCode ({@code -100 - button}) and
 * cannot be mapped - {@link #map(int)} returns -1 for them.
 */
public final class WinKeys {

    /** {lwjgl keycode, windows VK} pairs for everything a sane player binds. */
    private static final int[] MAP = {
            // escape, digits, punctuation
            1, 0x1B,                    // ESC
            2, 0x31, 3, 0x32, 4, 0x33, 5, 0x34, 6, 0x35, 7, 0x36, 8, 0x37, 9, 0x38, 10, 0x39,
            11, 0x30,                   // 0
            12, 0xBD, 13, 0xBB,         // - =
            14, 0x08, 15, 0x09,         // backspace, tab
            // letters Q..P
            16, 0x51, 17, 0x57, 18, 0x45, 19, 0x52, 20, 0x54, 21, 0x59, 22, 0x55,
            23, 0x49, 24, 0x4F, 25, 0x50,
            26, 0xDB, 27, 0xDD,         // [ ]
            28, 0x0D,                   // enter
            29, 0xA2,                   // left control
            // letters A..L
            30, 0x41, 31, 0x53, 32, 0x44, 33, 0x46, 34, 0x47, 35, 0x48, 36, 0x4A,
            37, 0x4B, 38, 0x4C,
            39, 0xBA, 40, 0xDE, 41, 0xC0, // ; ' `
            42, 0xA0,                   // left shift
            43, 0xDC,                   // backslash
            // letters Z..M
            44, 0x5A, 45, 0x58, 46, 0x43, 47, 0x56, 48, 0x42, 49, 0x4E, 50, 0x4D,
            51, 0xBC, 52, 0xBE, 53, 0xBF, // , . /
            54, 0xA1,                   // right shift
            55, 0x6A,                   // numpad *
            56, 0xA4,                   // left alt (menu)
            57, 0x20,                   // space
            58, 0x14,                   // capslock
            59, 0x70, 60, 0x71, 61, 0x72, 62, 0x73, 63, 0x74, 64, 0x75,
            65, 0x76, 66, 0x77, 67, 0x78, 68, 0x79, // F1..F10
            69, 0x90, 70, 0x91,         // numlock, scrolllock
            71, 0x67, 72, 0x68, 73, 0x69, 74, 0x6D, // numpad 7 8 9 -
            75, 0x64, 76, 0x65, 77, 0x66, 78, 0x6B, // numpad 4 5 6 +
            79, 0x61, 80, 0x62, 81, 0x63, 82, 0x60, 83, 0x6E, // numpad 1 2 3 0 .
            87, 0x7A, 88, 0x7B,         // F11, F12
            156, 0x0D,                  // numpad enter
            157, 0xA3,                  // right control
            181, 0x6F,                  // numpad /
            184, 0xA5,                  // right alt
            197, 0x13,                  // pause
            199, 0x24, 200, 0x26, 201, 0x21, // home up pgup
            203, 0x25, 205, 0x27,           // left right
            207, 0x23, 208, 0x28, 209, 0x22, // end down pgdn
            210, 0x2D, 211, 0x2E,           // insert delete
    };

    private static final int[] LWJGL_TO_VK = new int[256];
    /** Reverse table (VK -> LWJGL keycode), first mapping wins. */
    private static final int[] VK_TO_LWJGL = new int[256];

    static {
        for (int i = 0; i < LWJGL_TO_VK.length; i++) LWJGL_TO_VK[i] = -1;
        for (int i = 0; i < VK_TO_LWJGL.length; i++) VK_TO_LWJGL[i] = -1;
        for (int i = 0; i < MAP.length; i += 2) {
            int lwjgl = MAP[i];
            int vk = MAP[i + 1];
            if (lwjgl >= 0 && lwjgl < 256) LWJGL_TO_VK[lwjgl] = vk;
            if (vk >= 0 && vk < 256 && VK_TO_LWJGL[vk] < 0) VK_TO_LWJGL[vk] = lwjgl;
        }
    }

    private WinKeys() {
    }

    /**
     * A keybind is usable by the helper only if it is a keyboard key that
     * maps to a Windows virtual key.
     *
     * @param keyCode the {@code KeyBinding.getKeyCode()} value
     */
    public static boolean isUsable(int keyCode) {
        return keyCode > 0 && keyCode < 256 && LWJGL_TO_VK[keyCode] != -1;
    }

    /** @return the Windows VK for an LWJGL keycode, or -1 if unmappable. */
    public static int map(int keyCode) {
        if (keyCode <= 0 || keyCode >= 256) return -1;
        return LWJGL_TO_VK[keyCode];
    }

    /**
     * @return the LWJGL keycode a posted Windows VK arrives as (the round
     * trip through LWJGL's scancode handling), or -1 if unmappable. Used by
     * the headless simulator to apply exe key presses.
     */
    public static int unmap(int vk) {
        if (vk <= 0 || vk >= 256) return -1;
        return VK_TO_LWJGL[vk];
    }

    /** Human-readable name of an LWJGL keycode for log lines. */
    public static String name(int keyCode) {
        if (keyCode < 0) return "mouse" + (-keyCode - 100);
        if (keyCode == 0) return "none";
        try {
            Field[] fields = Keyboard.class.getFields();
            for (Field f : fields) {
                if (f.getType() == int.class && f.getName().startsWith("KEY_")
                        && f.getInt(null) == keyCode) {
                    return f.getName().substring(4).toLowerCase();
                }
            }
        } catch (Throwable ignored) {
        }
        return "key" + keyCode;
    }
}
