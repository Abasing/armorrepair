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

- 4.0.0 - MHOVER moves the cursor with SendInput (absolute, virtual desktop,
  SCREEN coordinates) instead of posting WM_MOUSEMOVE: the live 3.0.0 test
  proved posted mouse moves never reached LWJGL's mouse position, so the
  hover landed nowhere and the number-key swap hit whatever the player's real
  cursor hovered. New MSAVE/MREST save and restore the player's cursor around
  a flow. Unused commands dropped (MCLICK, MKEYDOWN, MKEYUP).
- 3.0.0 - original protocol: HELLO/PING/WINRECT/MHOVER(PostMessage, client
  coords)/MCLICK/MKEY/MKEYDOWN/MKEYUP/MCHAR/SLEEP/QUIT.
