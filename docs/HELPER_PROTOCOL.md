# Helper protocol (v4)

The ArmorRepairHelper exe speaks one command per line on stdin, one
response line on stdout. The Java side (`HelperBridge`) sends, the exe
answers. Commands are strictly sequential: one line in, one line out. If a
response ever times out (2.5 s) the bridge declares the helper dead, kills
it and starts a fresh process on the next use - a desynchronized pipe is
never reused.

| command | response | semantics |
| --- | --- | --- |
| `HELLO` | `OK <version> [dpi]` | handshake; caches the Minecraft window (pid + `LWJGL` window class) and matches the MC process' DPI awareness. `ERR NOPID` / `ERR NOWINDOW` on failure. |
| `PING` | `PONG` | heartbeat (the bridge pings every 5 s) |
| `WINRECT` | `OK <x> <y> <w> <h> <mini>` | the Minecraft window's client rect: `x,y` = client origin in SCREEN coordinates, `w,h` = client size, `mini` = 1 when minimized |
| `MHOVER <x> <y>` | `OK` | move the cursor to SCREEN coordinates `(x,y)` with `SendInput(MOUSEEVENTF_ABSOLUTE \| MOUSEEVENTF_MOVE \| MOUSEEVENTF_VIRTUALDESK)` - a REAL input event through the Windows input stack. Refuses coordinates outside the virtual desktop (`ERR SEND`). |
| `MSAVE` | `OK` | save the current cursor position (once per repair flow) |
| `MREST` | `OK` | restore the saved cursor position (`ERR NOSAVE` when nothing was saved) |
| `MKEY <vk> [holdMs]` | `OK` | tap a Windows virtual key: `WM_KEYDOWN` + hold (default 18 ms) + `WM_KEYUP`, posted to the Minecraft window with a proper scancode lParam |
| `MCHAR <text...>` | `OK` | one `WM_CHAR` per character (minimal UTF-8 decode). v4.2.0: the flow no longer types - the command goes out through the mod's macro keybind (an `MKEY` on the macro key, default TAB). The command stays in the protocol and in the WinPump model (the pinned TranslateMessage verdict). |
| `SLEEP <ms>` | `OK` | debug convenience, clamped to 0..10000 |
| `QUIT` | `OK` then exit 0 | graceful shutdown |

Errors: `ERR ARGS` (malformed), `ERR VK` (invalid virtual key), `ERR SEND`
(post/move failed), `ERR UNKNOWN` (unknown command), `ERR NOWINDOW` /
`ERR NOPID` / `ERR CURSOR` / `ERR NOSAVE`.

## Coordinate systems (memorize these)

- `WINRECT` returns the CLIENT rect with the client origin expressed in
  SCREEN coordinates (`ClientToScreen`). `w,h` are client sizes.
- `MHOVER` takes **SCREEN** coordinates. The mod computes them:
  `screen = clientOrigin + guiPoint * (clientSize / scaledSize)` where
  `guiPoint` comes from the live `Slot.xDisplayPosition/yDisplayPosition`
  plus `guiLeft/guiTop` (see ARCHITECTURE.md).
- Y axes: Windows messages and the SendInput target are TOP-DOWN; LWJGL's
  Mouse is BOTTOM-UP (`WindowsDisplay.transformY` flips it on arrival);
  Minecraft's GUI space is TOP-DOWN again (`GuiScreen.handleMouseInput`
  flips it back). Net effect: a top-down screen point sent through
  `MHOVER` lands on the same top-down GUI point - no manual inversion
  anywhere in the Java code.

## Why the mouse uses SendInput (the 3.0.0 postmortem, short version)

v3.0.0 posted `WM_MOUSEMOVE` with `PostMessage`. Three separate bugs, all
proven from one live SkyPVP log:

1. **Coordinate space mismatch**: the exe expected client coordinates, the
   mod sent screen coordinates - every hover landed a full window-origin
   away, deep in the main inventory grid.
2. **Posted mouse moves never moved the GUI cursor**: the hovered-slot
   verification (`GuiContainer.theSlot`) kept reporting the slot under the
   player's REAL cursor while the posted target sat elsewhere. Posted
   `WM_KEYDOWN`/`WM_CHAR` DO work (LWJGL2's WndProc queues them), but
   relying on posted mouse positions proved wrong.
3. **The flow pressed the digit anyway**: the old hover verify only WARNED
   ("continuing carefully") - so the digit swapped whatever the player's
   real cursor hovered. That is exactly how items from the main inventory
   landed in the hotbar.

v4 moves the real cursor with `SendInput` (hardware-level injection), the
Java side verifies the hover via `theSlot` before ANY key press, and an
unverified hover is a hard abort. The cursor is saved (`MSAVE`) before the
first hover and restored (`MREST`) on every exit path.

## Key message details that matter

- The `WM_KEYDOWN`/`WM_KEYUP` lParam carries the key's **scancode**
  (bits 16-23) and extended flag (bit 24), derived with
  `MapVirtualKey(vk, MAPVK_VK_TO_VSC_EX)`. LWJGL2 maps the posted key back
  to an LWJGL keycode from the VIRTUAL KEY (wParam) -
  `WindowsKeycodes.mapVirtualKeyToLWJGLCode` (verified against the shipped
  sources) - while the scancode feeds the L/R disambiguation and keeps the
  message identical to physical input. The lParam state bits (30/31) must
  be correct or LWJGL's per-VK down/up dedup filter eats the event; the
  helper sets them properly (down: 0/0, up: 1/1).
- Posted keys work WITHOUT the Minecraft window having focus (PostMessage
  delivers to the window queue); the `SendInput` cursor move lands inside
  the Minecraft window because the mod computes the target from the window
  rect, so the mouse message also only ever reaches Minecraft.
- The window is re-discovered automatically if it is recreated (fullscreen
  toggle) or a post fails.

## Lifecycle guarantees (the helper must never outlive Minecraft)

1. The JVM shutdown hook sends `QUIT` and destroys the process.
2. When the JVM dies, the stdin pipe closes -> `fgets` EOF -> the exe
   exits.
3. The exe itself watches the JVM process handle (`OpenProcess` +
   `WaitForSingleObject`) and exits the moment it is signaled.

## Testing

`native/protocol_test.sh` builds the mock (`-DHELPER_MOCK`, every Win32
call logged to stderr) and asserts every response line, the mocked input
calls, and the refusal paths (off-desktop moves, bad args, bad VKs). It
runs in CI on every pull request and every develop push.
