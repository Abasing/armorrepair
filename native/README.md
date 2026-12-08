# ArmorRepairHelper (native input bridge)

`ArmorRepairHelper.c` is the external helper exe the mod unpacks from its jar
and drives over stdin/stdout. It exists because ArmorRepair's exe input mode
performs every game-visible action as REAL input at the OS/window level - the
vanilla client then builds and sends every packet itself. The full
architecture and the protocol are documented in the comment header of the
source file; the Java side lives in
`src/main/java/net/zaminmc/armorrepair/helper/` (`HelperBridge` owns the
process, `NativeFlow` drives a repair flow through it).

## Building

Real Windows x64 exe (statically linked, only user32):

    x86_64-w64-mingw32-clang -O2 -Wall -Wextra -static \
        -o ArmorRepairHelper.exe ArmorRepairHelper.c -luser32

Any mingw-w64 toolchain works (llvm-mingw or gcc-mingw-w64). The exe is
committed to `src/main/resources/assets/armorrepair/native/ArmorRepairHelper.exe`
and bundled into the mod jar by the normal Gradle build - rebuild it whenever
the protocol changes and copy it there.

Mock build for protocol tests on Linux (every would-be Win32 call is logged
to stderr):

    cc -DHELPER_MOCK -O2 -Wall -Wextra -Werror -o helper_mock ArmorRepairHelper.c

Protocol regression test (builds the mock, asserts every response line and
mocked Win32 call):

    bash protocol_test.sh

## Version history

- 4.3.0 - new `MBTN <L|R|M> <1|0>` command: press/release a mouse button
  with SendInput (MOUSEEVENTF_xDOWN/xUP) - the same REAL input channel the
  cursor move uses. The bow helper's automated draw/release and the repair
  flow's right-click wear-back are built on it. A DOWN event is delivered
  to the window under the cursor, so it requires the Minecraft window to
  be the foreground window (ERR FOCUS otherwise - a click must never land
  in another app the user alt-tabbed into); the UP event skips that check
  so a held button can never stay stuck. A pre-4.3.0 helper answers
  ERR UNKNOWN and the callers fall back.
- 4.2.0 - new `MCHORD <modVk> <keyVk>` command: hold the modifier, tap the
  key, release the modifier - the vanilla Ctrl+Q whole-stack drop as ONE
  real input chord. The modifier stays down ~40 ms after the key's
  WM_KEYUP so the client tick that drains the key press reads it as held
  (GuiScreen.isCtrlKeyDown). A failed key post releases the modifier again
  - a stuck Ctrl would break every later keypress. A pre-4.2.0 helper
  answers ERR UNKNOWN and the mod falls back to per-item taps.
- fix (build 14, protocol still 4.0.0) - `readWindowRect` handed an
  uninitialized `POINT` to `ClientToScreen`, which transforms the point it
  is GIVEN instead of writing the client origin into it: live 4.2.0-13
  produced "WINRECT: ERR RECT -1091305472 <y> 1920 1137" (y drifted by 46
  per attempt, size stayed valid) and the same signature explains the
  misattributed 4.1.0 "stale HWND" origin of -1141505040. `rectSane`
  refused every garbage read (nothing was ever moved); the `POINT` is now
  initialized with the client rect's top-left, and the mock build runs the
  REAL winRect/readWindowRect/rectSane path with a geometry layer that
  trips the test if an uninitialized point reaches ClientToScreen again.
- 4.0.0 - MHOVER moves the cursor with SendInput (absolute, virtual desktop,
  SCREEN coordinates) instead of posting WM_MOUSEMOVE: the live 3.0.0 test
  proved posted mouse moves never reached LWJGL's mouse position, so the
  hover landed nowhere and the number-key swap hit whatever the player's real
  cursor hovered. New MSAVE/MREST save and restore the player's cursor around
  a flow. Unused commands dropped (MCLICK, MKEYDOWN, MKEYUP).
- 3.0.0 - original protocol: HELLO/PING/WINRECT/MHOVER(PostMessage, client
  coords)/MCLICK/MKEY/MKEYDOWN/MKEYUP/MCHAR/SLEEP/QUIT.

## v4.1.0 test hooks (mock build only)

`protocol_test.sh` drives the shared logic through two mock-only commands
and environment knobs:

- `DIAGDPI <parent> <window> [readback]` - runs the real `dpiPlan()`
  decision and prints `PLAN target=... verifiable=... readback=...
  matched=...`;
- `DIAGNORM <sx> <sy>` - runs the real `normalizeAbsolute()` SendInput
  math (`N <nx> <ny>`, `ERR RANGE` off-desktop);
- `AR_MOCK_DESK="vx vy vw vh"` - the virtual desktop metrics (negative
  origins for multi-monitor tests);
- `AR_MOCK_ORIGIN="x y"` / `AR_MOCK_RECT="x y w h"` - the client origin /
  client rect the mock GetClientRect+ClientToScreen produce (invalid
  geometry tests);
- `AR_MOCK_MISS="dx dy"` - the modeled cursor lands offset, which must
  surface as `ERR MOVE` with both points.
- `AR_MOCK_FOCUS=0` - the Minecraft window is NOT the foreground window;
  every `MBTN ... 1` (down) must answer `ERR FOCUS` while `MBTN ... 0`
  (up) still succeeds (a held button can never stay stuck);
- `AR_MOCK_SENDFAIL=1` - the SendInput button submission fails (`ERR SEND`).

The real build exposes none of these; it verifies itself at runtime via
the HELLO DPI fields and the MHOVER readback.
