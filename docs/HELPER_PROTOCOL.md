# Helper protocol (v4 / 4.3.0)

Helper build 4.1.0 verifies its own DPI awareness by readback and its own
cursor moves by reading the cursor back. The protocol gained diagnostic
fields (HELLO), virtual-desktop metrics (WINRECT) and a cursor-arrival
readback (MHOVER); the Java parser accepts both the new and the legacy
forms, so a mod build always works with the helper build bundled in the
same jar.

4.3.0 adds `MBTN` - mouse button DOWN/UP as a real SendInput event (the
bow helper's automated draw and the repair flow's right-click wear-back).
Nothing changed for the existing commands; a pre-4.3.0 helper answers
`ERR UNKNOWN` to MBTN and callers fall back (the repair flow re-opens the
inventory swap; the bow helper reports "helper update required" and stays
off).

4.1.1 changes NOTHING on the wire - it changes the MHOVER readback from a
single sample to a bounded settle poll (see the MHOVER row): SendInput only
queues the injected event, so an immediate readback can catch the cursor at
its pre-move position and answer a false `ERR MOVE` (the live 4.2.0-17 run:
"ERR MOVE 936 457 960 591" with 960,591 = the parked pre-move position,
~5% of moves, twice in a row through rollbacks). The arrival requirement
itself is unchanged - a genuinely non-arriving move still answers
`ERR MOVE` after the settle window.

The ArmorRepairHelper exe speaks one command per line on stdin, one
response line on stdout. The Java side (`HelperBridge`) sends, the exe
answers. Commands are strictly sequential: one line in, one line out. If a
response ever times out (2.5 s) the bridge declares the helper dead, kills
it and starts a fresh process on the next use - a desynchronized pipe is
never reused.

| command | response | semantics |
| --- | --- | --- |
| `HELLO` | `OK <version> pA=<n> hA=<n> wA=<n> matched=<0\|1>` | handshake; caches the Minecraft window (pid + `LWJGL` window class). The DPI fields are the parent JVM's awareness, the helper's READBACK value and the window's effective awareness (all `0` unaware / `1` system / `2` per-monitor / `-1` query unsupported on this Windows build). `matched=1` only when the readback equals the target awareness - a called-but-ignored setter is NEVER a match. `ERR NOPID` / `ERR NOWINDOW` on failure. |
| `PING` | `PONG` | heartbeat (the bridge pings every 5 s) |
| `WINRECT` | `OK <x> <y> <w> <h> <mini> <vx> <vy> <vw> <vh>` | the Minecraft window's client rect: `x,y` = client origin in SCREEN coordinates, `w,h` = client size, `mini` = 1 when minimized, `vx/vy/vw/vh` = the virtual desktop metrics in the SAME awareness space (all `-1` when the helper predates 4.1.0). The read runs in the window's own DPI context when it differs from the helper's process default. |
| `MHOVER <x> <y>` | `OK <ax> <ay> <px> <py>` / `ERR MOVE <x> <y> <ax> <ay>` | move the cursor to SCREEN coordinates `(x,y)` with `SendInput(MOUSEEVENTF_ABSOLUTE \| MOUSEEVENTF_MOVE \| MOUSEEVENTF_VIRTUALDESK)` - a REAL input event through the Windows input stack. Refuses coordinates outside the virtual desktop (`ERR SEND`). v4.1.0: after the move the cursor is READ BACK (`GetCursorPos` + `GetPhysicalCursorPos`); `OK` carries actual + physical position, `ERR MOVE` carries the requested and the actual point when the cursor did not arrive (1 px slack covers normalization rounding). v4.1.1: the readback polls a bounded settle window (~60 ms) instead of sampling exactly once - the injected move is applied by the system input processing a moment after SendInput returns, and an immediate sample can falsely see the pre-move position. |
| `MSAVE` | `OK` | save the current cursor position (once per repair flow) |
| `MREST` | `OK` | restore the saved cursor position (`ERR NOSAVE` when nothing was saved) |
| `MKEY <vk> [holdMs]` | `OK` | tap a Windows virtual key: `WM_KEYDOWN` + hold (default 18 ms) + `WM_KEYUP`, posted to the Minecraft window with a proper scancode lParam |
| `MCHORD <modVk> <keyVk>` | `OK` | v4.2.0: hold mod, tap key, release mod - the vanilla Ctrl+Q whole-stack drop as ONE input chord. The modifier is NEVER left down on a failed key post. |
| `MBTN <L\|R\|M> <1\|0>` | `OK` / `ERR FOCUS` / `ERR SEND` | v4.3.0: press (`1`) or release (`0`) a mouse button with `SendInput(MOUSEEVENTF_xDOWN/xUP)` - a REAL input event through the Windows input stack, exactly like the cursor move. Used by the bow helper (draw/release) and the repair flow (the right-click wear-back). A DOWN event is delivered to the window UNDER THE CURSOR, so it requires the Minecraft window to be the FOREGROUND window - `ERR FOCUS` otherwise (a click must never land in another app the user alt-tabbed into). The UP event skips that check ON PURPOSE: releasing a held button must always succeed so the button can never stay stuck (the Java cleanup paths rely on this). |
| `MCHAR <text...>` | `OK` | one `WM_CHAR` per character (minimal UTF-8 decode). v4.2.0: the flow no longer types - the command goes out through the mod's macro keybind (an `MKEY` on the macro key, default TAB). The command stays in the protocol and in the WinPump model (the pinned TranslateMessage verdict). |
| `SLEEP <ms>` | `OK` | debug convenience, clamped to 0..10000 |
| `QUIT` | `OK` then exit 0 | graceful shutdown |

Errors: `ERR ARGS` (malformed), `ERR VK` (invalid virtual key), `ERR SEND`
(post/move failed or off-desktop), `ERR MOVE` (submitted but the cursor
did not reach the requested point), `ERR FOCUS` (MBTN down with the
Minecraft window not foreground), `ERR UNKNOWN` (unknown command),
`ERR NOWINDOW` / `ERR NOPID` / `ERR CURSOR` / `ERR NOSAVE`.

## DPI awareness (v4.1.0)

The 4.0.0 helper treated `PROCESS_SYSTEM_DPI_AWARE` and
`PROCESS_PER_MONITOR_DPI_AWARE` identically: it called
`SetProcessDPIAware()` for any non-zero parent value and claimed a match
just because a setter was called. `SetProcessDPIAware()` only ever sets
SYSTEM awareness (MSDN), so a per-monitor parent silently degraded to
system awareness while the helper reported success.

4.1.0 instead:

1. queries the parent JVM's awareness (`GetProcessDpiAwareness`, shcore,
   Win8.1+; `GetProcessDPIAware` fallback, Vista+);
2. picks the target: the MC window's EFFECTIVE awareness when the Win10
   window query exists (`GetWindowDpiAwarenessContext` +
   `GetAwarenessFromDpiAwarenessContext`), else the parent process value;
3. requests it with the API that can express it:
   `SetProcessDpiAwareness(PROCESS_PER_MONITOR_DPI_AWARE)` for 2,
   `SetProcessDPIAware()` for 1, nothing for 0;
4. READS THE AWARENESS BACK and reports `matched=1` only when the readback
   equals the target (a pre-Win8.1 per-monitor downgrade to system
   awareness therefore reports itself honestly);
5. when the window's effective awareness differs from the helper's process
   awareness, scopes EVERY coordinate operation (WINRECT reads, MHOVER
   move + readback, MSAVE/MREST) in
   `SetThreadDpiAwarenessContext(window context)`, restored immediately
   after - the documented way to interact with a window whose awareness
   differs from the calling thread. The scope is explicit and the previous
   context is always restored.

Everything is resolved dynamically, so the helper still runs on Win7
(no shcore, no window contexts). Windows 10 22H2 is the reference platform;
Win7 is "must not break", not "verified".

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
calls, and the refusal paths (off-desktop moves, bad args, bad VKs). Since
4.1.0 the shared `normalizeAbsolute()` math and the pure `dpiPlan()`
decision are unit-tested through the mock-only commands `DIAGNORM` /
`DIAGDPI` (11 DPI cases: all three awareness values, window precedence,
unknown-parent fallback, setter-called-but-readback-differs must never
report a match) plus env-knobbed runs (`AR_MOCK_DESK` for negative virtual
desktops, `AR_MOCK_ORIGIN`/`AR_MOCK_RECT` for window geometry incl.
invalid rects, `AR_MOCK_MISS` for a cursor that fails to arrive -> the
`ERR MOVE` path, `AR_MOCK_MISS="1 0"` for the 1 px rounding slack). It
runs in CI on every pull request and every develop push. The mock build
still trips the test when anything but the freshly-read client origin
reaches `ClientToScreen` (the 4.2.0-13 uninitialized-POINT regression).
