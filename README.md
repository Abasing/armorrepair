# ArmorRepair (Forge 1.8.9)

[![build](https://github.com/Abasing/armorrepair/actions/workflows/build.yml/badge.svg)](https://github.com/Abasing/armorrepair/actions/workflows/build.yml)
[![release](https://github.com/Abasing/armorrepair/actions/workflows/release.yml/badge.svg)](https://github.com/Abasing/armorrepair/actions/workflows/release.yml)

Client-side armor repair keybind for Forge 1.8.9. Press the repair key
(default **Y**, twice - see the double-press safety) and the mod moves
exactly ONE armor piece - the most damaged one you are wearing - into your
repair slot (default hotbar slot **3**) and puts it in your hand. Repair it
with the macro key (default **TAB**) and the mod puts it back on your body
by itself. No repair command is ever sent by the flow - the repair is your
own key press, exactly like typing it into the chat yourself.

When the armor gets low mid-fight the flow also starts by itself (config
`autoRepairBelow`, default 30%) and tells you in chat BEFORE it swaps
anything. When you are calm, the mod also drops the empty bottles that
drunk potions leave in your hotbar, one per pass. Every action is
announced, every step is verified. A restoration is only ever reported as
done when the synced view CONFIRMS both sides - the repaired piece back on
your body AND the repair slot empty of it; a wear-back that did not land is
reported as the failure it is, naming the slot the piece still sits in.
When an empty hotbar slot exists, the repair slot's occupier moves to a
named slot and comes right back; with a FULL hotbar the piece is swapped
directly with the occupier through the same number-key swap - vanilla puts
the occupier into the first free inventory slot and the outcome line names
where it went. No empty-slot requirement: you manage your inventory space.

The external helper exe performs every game-visible action at the OS level
(real E key, real cursor moves, real digit keys); a headless end-to-end
test (342 checks) runs the real flow engine against a two-layer simulator
of the OS/LWJGL input layer and the vanilla mechanics on every push.
The [CHANGELOG](CHANGELOG.md) has the full history.

- [How it works](#how-it-works)
- [The repair keybind](#the-repair-keybind)
- [The automatic repair](#the-automatic-repair)
- [The empty-bottle drop](#the-empty-bottle-drop)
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

In exe mode the flow is:

```
double-Y (the keybind) - or the auto trigger under autoRepairBelow
 ├─ IF the repair slot (default 3) holds an item:
 │    WITH an empty hotbar slot: that item swaps to the last empty slot
 │    (announced in chat, and put back after the re-equip)
 │    WITH a FULL hotbar: the piece swaps DIRECTLY with the occupier
 │    (vanilla relocates it to the first free inventory slot; the
 │    outcome line names where it went - no empty-slot requirement)
 ├─ inventory key pressed through the exe (the vanilla E path: C16 + screen)
 ├─ cursor moves onto the armor slot (real SendInput)
 ├─ hover VERIFIED via GuiContainer.theSlot   <- hard abort if it is not
 ├─ digit key                                 <- vanilla mode-2 swap packet
 ├─ inventory key pressed again               <- vanilla close path (C0D)
 ├─ digit key                                 <- vanilla selects the slot (C09)
 ├─ the piece is HELD (the "repair it now" prompt is part of the
 │    pre-swap hint since 4.3.1 - two chat lines per cycle total)
 ├─ WATCH: the synced durability is polled - no keys, no packets
 │    repair lands (damage drops)  -> the piece is swapped back onto your
 │                                      body, the held item is restored
 │    10 s without a repair        -> the piece is re-equipped UNREPAIRED
 │                                      with a clear warning
 │                                      (wearBackOnTimeout, default on)
 └─ the repair slot's item returns to its slot, your cursor is restored
```

The 4.2.1 lesson still stands: the flow itself never sends the repair
command. The command went out unrepaired when the MOD held the piece (a
desync the server never explained); it always works when YOU press the key
while holding it - so the repair stays your key press and the mod only
watches the synced durability to know when to re-equip.

The re-equip itself is verified, not assumed (4.3.1): after the restore
swap the synced view must show the piece back in its armor slot AND the
repair slot empty of it. If the server rejected or undid the swap, the flow
re-presses the digit a bounded number of times and then reports a failed
restoration - a red line naming the slot the piece still sits in - and
never a success. The same truth check guards the exe flow's result: a
"back on your body" note is only echoed when a fresh snapshot agrees.

While the flow's own screens are open, your clicks are dead and your keys
are swallowed (except Esc/inventory key to bail out) - an accidental click
can never drop or shuffle items mid-swap (`guardInput`, default on). During
the watch no screens are open and no keys are pressed - your macro key
reaches the game untouched.

## The repair keybind

Default **Y**, rebindable under Options > Controls > Armor Repair.
- **double-press safety (default on)**: the key must be pressed TWICE within
  half a second before a flow starts - a single accidental press mid-fight
  does nothing but draw one gray hint line. Toggle with
  `/armorrepair safety on|off`.
- exactly ONE piece per trigger: the equipped piece with the **lowest
  remaining durability in percent** (ties: largest absolute damage). Pieces
  at 100% are never touched.
- uses the configured **repair slot** (default hotbar slot 3): the piece is
  swapped into THAT slot. When the slot holds an item, the item first moves
  to the last empty hotbar slot (a pure two-way hotbar swap, announced in
  chat) and returns right after the re-equip. With NO empty hotbar slot the
  piece is swapped DIRECTLY with the occupier (4.3.1): vanilla relocates it
  to the first free inventory slot - or pure-swaps it when it is itself
  armor of that slot's type - and the outcome line names where it went. A
  COMPLETELY full inventory makes the swap a vanilla no-op: the flow
  verifies, fails cleanly and nothing moved. You manage your inventory
  space; nothing is ever refused for a full hotbar.
- spam protection: presses are drained while a flow runs or the cooldown
  (1 s default) is active - a hammered key can never queue a burst.

## The automatic repair

Fights are when you cannot watch durability bars, so the flow can start
itself: `autoRepairBelow` (default **30**) triggers it when the most damaged
worn piece falls under that remaining-durability percent.

- a yellow chat hint names the piece and the slot BEFORE anything is
  swapped ("auto: chestplate (27% left) - swapping it into hotbar slot 3").
- everything else is the same flow: swap, hold, your TAB repair, automatic
  re-equip (or the clear "re-equipped UNREPAIRED" warning on timeout).
- after an automatic run that ended WITHOUT a confirmed repair, the trigger
  backs off for `autoRetryTicks` (default 30 s) so a fight never turns into
  a swap/hold/timeout loop.
- set `autoRepairBelow: 0` for keybind-only repairs.

## The empty-bottle drop

Drinking a potion leaves an empty glass bottle in the hotbar slot. When you
are calm - no attacks, item uses or damage for two seconds - the mod holds
one bottle, presses Q once (the vanilla drop) and gives you your held item
back. One bottle per pass; since 4.3.1 the drop is visible in game and the
chat stays quiet (the console logs it).

- only the bare bottle item is matched: **potions are never dropped** - a
  water bottle is a potion item, not a bottle.
- no inventory screen is opened and the held-item swap is verified before
  the drop: if you moved things mid-drop, the op aborts with nothing lost.
- off when you set `dropEmptyBottles: false`.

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
| `cooldownTicks` | `20` | anti-spam cooldown after every flow |
| `requireDoublePress` | `true` | the repair key must be pressed twice (safety) |
| `repairSlot` | `3` | the hotbar slot the repair flow uses (1-9) |
| `autoWearBack` | `true` | re-equip the piece when your repair lands (false = hold-only) |
| `repairWaitTicks` | `200` | how long the wear-back watch waits (10 s) |
| `wearBackOnTimeout` | `true` | re-equip unrepaired on timeout (with a warning) |
| `autoRepairBelow` | `30` | auto-trigger the flow under this durability percent (0 = off) |
| `autoRetryTicks` | `600` | backoff after an auto run without a confirmed repair |
| `dropEmptyBottles` | `true` | hold-and-drop empty potion bottles when you are calm |
| `guardInput` | `true` | block your clicks/keys on the flow's screens |
| `debug` | `false` | verbose console narrative (`/armorrepair debug` toggles) |
| `guiAssist` | `true` | packet-mode only: open the inventory screen around clicks |

(`successPattern` / `failurePatterns` / `repairTimeoutTicks` /
`preferHealPotion` are unused since v4.2.2 and kept for config
compatibility.)

## Requirements / notes

- **Windows** for exe mode (the helper is a native x64 binary). On other
  systems - or when the helper cannot start - the mod falls back to packet
  mode for that flow (a console-log note since 4.3.1, no chat noise).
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
bash headless/run.sh                # headless END-TO-END test (297 checks:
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
