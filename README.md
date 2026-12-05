# ArmorRepair (Forge 1.8.9)

[![build](https://github.com/Abasing/armorrepair/actions/workflows/build.yml/badge.svg)](https://github.com/Abasing/armorrepair/actions/workflows/build.yml)
[![release](https://github.com/Abasing/armorrepair/actions/workflows/release.yml/badge.svg)](https://github.com/Abasing/armorrepair/actions/workflows/release.yml)

Client-side armor repair keybind for Forge 1.8.9. Press the repair key
(default **Y**, twice - see the double-press safety) and the mod moves
exactly ONE armor piece - the most damaged one you are wearing - into an
empty hotbar slot and puts it in your hand. **That is all it does (v4.2.2
hold-only flow): no repair command is sent, nothing is swapped back - YOU
repair the piece (macro key or chat) and re-equip it.** Nothing automatic,
nothing silent: every action is a deliberate keypress.

**v4.2.2:** the flow ends at the hold. The 4.2.1 automatic repair is gone:
on the live server the mod-sent command never repaired the mod-held piece
(the "ghost item" desync), while the same command always worked when the
PLAYER held the piece - so the mod now stops right there and leaves the
rest to you. The macro keybind (default **TAB**, rebindable) is your own
manual repair key: one real press sends `/repair hand` exactly like a chat
Enter would - no chat screen, no typing, nothing to mis-type. The mod is a
pure coordinator otherwise: the external helper exe performs every
game-visible action at the OS level, including opening the inventory with
the real E key; a headless end-to-end test (212 checks) runs the real flow
engine against a two-layer simulator of the OS/LWJGL input layer and the
vanilla mechanics on every push. **v4.0.0** removed the automatic
durability scan (manual repairs only). The [CHANGELOG](CHANGELOG.md) has
the full history.

- [How it works](#how-it-works)
- [The repair keybind](#the-repair-keybind)
- [Commands](#commands)
- [Config](#config)
- [Building](#building)
- [Engineering documentation](#engineering-documentation)

## How it works

Two input modes, selected by `inputMode` in the config:

- **`exe` (default)** - an external helper exe (owned by the mod, unpacked
  to `config/armorrepair/`, killed automatically when Minecraft exits)
  performs every game-visible action as REAL input: the inventory key is
  pressed for real (the vanilla client opens the screen and sends C16/C0D
  itself), the cursor is moved onto the armor slot with a genuine
  `SendInput` event, the hotbar digit keys are posted as real window
  messages - and the repair command goes out with one real press of the
  repair-macro key (default TAB), which the mod turns into the exact
  packet a chat Enter would build. The vanilla client builds and sends
  every packet itself. The mod only READS state to verify each step - and
  it verifies the hover before every key press: the flow refuses to press
  anything unless the game itself confirms the armor slot as the hovered
  one (`GuiContainer.theSlot`).
- **`packet` (fallback)** - the v2.x path: the mod itself performs the
  `PlayerControllerMP.windowClick` mode-2 swaps, C09 held-item changes and
  `sendChatMessage` inside a vanilla C16/C0D inventory-screen session.

In exe mode the flow is (v4.2.2 - it ENDS at the hold):

```
double-Y (the keybind)
 ├─ inventory key pressed through the exe (the vanilla E path: C16 + screen)
 ├─ cursor moves onto the armor slot (real SendInput)
 ├─ hover VERIFIED via GuiContainer.theSlot   <- hard abort if it is not
 ├─ digit key                                 <- vanilla mode-2 swap packet
 ├─ inventory key pressed again               <- vanilla close path (C0D)
 ├─ digit key                                 <- vanilla selects the slot (C09)
 └─ the piece is HELD in your hand - STOP.    <- no command, no swap-back,
                                                no potion; your cursor is
                                                restored and YOU repair the
                                                piece (TAB or chat) and
                                                re-equip it by hand
```

While the flow's own screens are open, your clicks are dead and your keys
are swallowed (except Esc/inventory key to bail out) - an accidental click
can never drop or shuffle items mid-swap (`guardInput`, default on).

## The repair keybind

Default **Y**, rebindable under Options > Controls > Armor Repair.
- **double-press safety (default on)**: the key must be pressed TWICE within
  half a second before a flow starts - a single accidental press mid-fight
  does nothing but draw one gray hint line. Toggle with
  `/armorrepair safety on|off`.
- exactly ONE piece per trigger: the equipped piece with the **lowest
  remaining durability in percent** (ties: largest absolute damage). Pieces
  at 100% are never touched.
- requires an **empty hotbar slot** bound to a keyboard key (the helper
  presses that digit). No free slot -> a clean red chat line, nothing moved.
- spam protection: presses are drained while a flow runs or the cooldown
  (1 s default) is active - a hammered key can never queue a burst.

## The repair macro key

Default **TAB**, rebindable under Options > Controls > Armor Repair (the
same category). A real press - yours, while YOU hold the piece - sends the
configured command (`command`, default `/repair hand`) IMMEDIATELY, exactly
like typing it into the chat and pressing Enter:
same packet (`C01PacketChatMessage`), built by the same vanilla code path
(Forge's `GuiScreen.sendChatMessage`), with the command in your chat
up-arrow history. No chat screen is opened, nothing is typed, nothing can
be mis-typed or duplicated.

- vanilla gating applies: while ANY screen is open the key is swallowed by
  that screen (Minecraft never ticks keybinds then) - the send can only
  happen in-game, like a chat message you type.
- TAB is also the vanilla player-list key: a macro press makes the list
  flash for the hold duration (~18 ms through the exe). Cosmetic only.
- rebind it to a free key if you use TAB a lot; the exe flow follows the
  binding automatically.

## Commands

`/armorrepair` (alias `/repairarmor`):

| sub | effect |
| --- | --- |
| `status` | state, keybind, input mode, helper exe, cooldown, config summary |
| `repair` | trigger ONE flow now - the same thing the keybind does |
| `debug [on\|off]` | toggle the verbose console narrative (default off, persisted) |
| `safety [on\|off]` | toggle the double-press requirement (default on, persisted) |
| `on` / `off` | enable/disable the keybind and `/armorrepair repair` |
| `test` | one narrated diagnostic flow with a PASS/FAIL verdict (a server permission denial counts as PASS - it proves the chain works) |
| `diagnose` | cursor-only diagnostic: moves the REAL Windows cursor to the helmet slot and reports the whole coordinate chain in the log under `[AR-DIAG]` - NEVER presses a digit, swaps an item or sends a command (nothing can be repaired or moved) |
| `reload` | re-read `config/armorrepair.cfg` |
| `restart` | restart the helper exe |

## Config

`config/armorrepair.cfg` - everything is documented in the file itself and
shown by `/armorrepair status`. Highlights:

| key | default | meaning |
| --- | --- | --- |
| `inputMode` | `exe` | `exe` = external helper (recommended), `packet` = legacy |
| `command` | `/repair hand` | the command the macro key press sends while the piece is held |
| `successPattern` | SkyPVP line | regex matched against the server's reply |
| `cooldownTicks` | `20` | anti-spam cooldown after every flow |
| `requireDoublePress` | `true` | the repair key must be pressed twice (safety) |
| `preferHealPotion` | `true` | select the hotbar splash healing potion afterwards |
| `guardInput` | `true` | block your clicks/keys on the flow's screens |
| `debug` | `false` | verbose console narrative (`/armorrepair debug` toggles) |
| `guiAssist` | `true` | packet-mode only: open the inventory screen around clicks |

## Requirements / notes

- **Windows** for exe mode (the helper is a native x64 binary). On other
  systems - or when the helper cannot start - the mod falls back to packet
  mode for that flow and warns once in chat.
- Antivirus note: the helper is an unsigned ~72 KB binary that moves the
  cursor and posts window input; some AVs may flag it. Whitelist
  `<gameDir>/config/armorrepair/ArmorRepairHelper.exe` (or the mod jar) if
  it gets quarantined - `/armorrepair status` shows whether it is running,
  `/armorrepair restart` retries. The exe lives in the mod's config folder
  (NOT a temp dir), with a README.txt next to it explaining what it is.

## Building

The project pins the classic 1.8.9 toolchain - Gradle 2.14.1 on **Java 8**
(easiest via the `eclipse-temurin:8-jdk` container, which is exactly what CI
uses):

```
./gradlew --no-daemon build          # build/libs/ArmorRepair-<version>.jar
```

The helper exe is committed under
`src/main/resources/assets/armorrepair/native/` and bundled automatically.
Rebuild it from `native/ArmorRepairHelper.c` when the protocol changes:

```
x86_64-w64-mingw32-clang -O2 -Wall -Wextra -static \
    -o ArmorRepairHelper.exe native/ArmorRepairHelper.c -luser32
bash native/protocol_test.sh        # protocol regression test (mock build)
bash headless/run.sh                # headless END-TO-END test (212 checks:
                                    #   the real flow engine vs the simulator)
```

Validation on a real Windows client (`/armorrepair test`) has its own
runbook: [docs/LIVE_TEST.md](docs/LIVE_TEST.md).

Full toolchain reconstruction (including JDK 8 / Gradle / mingw downloads)
is documented in [docs/TOOLCHAIN.md](docs/TOOLCHAIN.md).

## Engineering documentation

- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) - the state machine, both
  input modes, the verified-hover flow, the input guard
- [docs/HELPER_PROTOCOL.md](docs/HELPER_PROTOCOL.md) - the helper exe line
  protocol (v4) and its semantics
- [docs/TOOLCHAIN.md](docs/TOOLCHAIN.md) - rebuilding the dev environment
  from zero (survives environment resets)
- [docs/ENGINEERING_LOG.md](docs/ENGINEERING_LOG.md) - the hard-won facts:
  container/slot layouts, LWJGL2 input internals, reobfuscation rules, and
  the postmortems behind every design decision
- [CHANGELOG.md](CHANGELOG.md) - version history
- [CONTRIBUTING.md](CONTRIBUTING.md) - how to contribute

## License

MIT - see [LICENSE.txt](LICENSE.txt).
