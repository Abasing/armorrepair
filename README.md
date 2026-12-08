# ArmorRepair (Forge 1.8.9)

[![build](https://github.com/Abasing/armorrepair/actions/workflows/build.yml/badge.svg)](https://github.com/Abasing/armorrepair/actions/workflows/build.yml)
[![release](https://github.com/Abasing/armorrepair/actions/workflows/release.yml/badge.svg)](https://github.com/Abasing/armorrepair/actions/workflows/release.yml)

Client-side armor repair for Forge 1.8.9 with three modes - pick one with
`/armorrepair mode manual|semi|full`:

- **manual** (default) - press the repair key (default **Y**, twice - see the
  double-press safety) and the mod moves exactly ONE armor piece - the most
  damaged one you are wearing - into your repair slot (default hotbar slot
  **3**) and puts it in your hand. Repair it with the macro key (default
  **TAB**) and the mod puts it back on your body by itself. No command is
  ever sent by the flow - the repair is your own key press.
- **semi** - the key stages and holds the piece, then the flow sends the
  repair command TWICE itself (the exact chat-Enter packet; the second send
  catches the race where the first one repairs nothing) and wears the piece
  back when the damage drops.
- **full** - like semi, and the flow also starts itself when armor gets low
  (`autoRepairBelow`, default 30%), with a chat hint BEFORE it swaps anything.

When you are calm, the mod also drops the empty bottles that drunk potions
leave in your hotbar - whole stacks, and every bottle slot in one calm
window (4.4.3). Every action is announced, every step is
verified. A restoration is only ever reported as done when the synced view
CONFIRMS both sides - the repaired piece back on your body AND the repair
slot empty of it; a wear-back that did not land is reported as the failure
it is, naming the slot the piece still sits in. And the flow NEVER moves an
existing hotbar item (4.4.2): the repair slot is used while it is EMPTY;
when it holds an item, the last FREE hotbar slot stages instead and the
occupier stays exactly where it is - with a completely full hotbar the
request is refused before anything is clicked. That also makes an occupied
repair slot exactly as fast as a free one: the relocation round-trips of
older versions are gone. And since 4.4.5 the cycle itself is faster: every
step confirms as soon as the synced inventory shows it instead of waiting
out fixed delays, the semi/full send gap ends the moment the first send
repairs the piece, and a verified repair re-arms the key after half a
second instead of the full cooldown - the whole set repairs one piece
after another. And since 4.6.0 the wear-back no longer opens the
inventory at all: the piece is selected in the repair slot and the helper
presses the REAL right mouse button - vanilla equips the armor onto the
empty slot, the way you would do it by hand. The inventory swap stays as
the automatic fallback (a spare already in the slot, a chest or entity
under the crosshair, a refused click - the verified swap carries it).

The jar also carries three extras, so one mod does everything:

- **AimHelper** - the standalone aim-assist feature (toggle key **G**, GUI
  key **H**, `/aimhelper add|remove <player-name>` to never target a
  player). Pauses itself while any menu is open. Every setting and the
  ignore list are saved to the config.
- **BowHelper** - the bow-boost helper (4.6.0): draw your bow manually
  once and the helper records the exact draw duration; while the
  activation key (default **Left Ctrl**, rebindable) stays held together
  with the bow, it repeats that duration at your own release-to-next-draw
  rhythm - the helper exe presses and releases the real right mouse
  button for exactly the recorded time, the vanilla client sends its own
  packets, and your aim and camera are never touched. **fresh** repeats
  the latest recording, **best** repeats the stored one (persisted across
  restarts). A burst is always armed by one manual draw - the key alone
  never fires (Left Ctrl is also the sprint key). `/bowhelper`
  status|on|off|mode|reset.
- **input QoL** - the chat opens on a double-tap of **T**, chests and ender
  chests open on a double right-click, and the cinematic camera never turns
  on by accident. Each guard is switchable.

The external helper exe performs every game-visible action at the OS level
(real E key, real cursor moves, real digit keys, real mouse buttons); a
headless end-to-end test (567 checks) runs the real flow engine and the
real bow-helper engine against a two-layer simulator of the OS/LWJGL input
layer and the vanilla mechanics on every push.
The [CHANGELOG](CHANGELOG.md) has the full history.

- [How it works](#how-it-works)
- [The repair modes](#the-repair-modes)
- [The repair keybind](#the-repair-keybind)
- [The repair macro key](#the-repair-macro-key)
- [The empty-bottle drop](#the-empty-bottle-drop)
- [The AimHelper](#the-aimhelper)
- [The BowHelper](#the-bowhelper)
- [The flow input lock](#the-flow-input-lock)
- [Input QoL](#input-qol)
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
 ├─ IF the repair slot (default 3) holds an item: the flow stages into the
 │    last FREE hotbar slot instead (announced in chat) - the item in the
 │    repair slot STAYS where it is, nothing of yours is ever moved;
 │    a completely FULL hotbar refuses the request before anything happens
 ├─ inventory key pressed through the exe (the vanilla E path: C16 + screen)
 ├─ cursor moves onto the armor slot (real SendInput)
 ├─ hover VERIFIED via GuiContainer.theSlot   <- hard abort if it is not
 ├─ digit key                                 <- vanilla mode-2 swap packet
 ├─ inventory key pressed again               <- vanilla close path (C0D)
 ├─ digit key                                 <- vanilla selects the slot (C09)
 ├─ the piece is HELD
 ├─ manual mode:  nothing is sent - YOU press the macro key (TAB)
 ├─ semi/full:    the flow sends the repair command TWICE itself
 │    (exe mode: two real macro-key presses through the helper, each
 │     verified - a press that does not land is replaced by the exact
 │     chat-Enter packet; packet mode: the chat-Enter packet, twice)
 ├─ WATCH: the synced durability is polled - no clicks, no packets
 │    repair lands (damage drops)  -> the piece is swapped back onto your
 │                                      body, the held item is restored
 │    10 s without a repair        -> the piece is re-equipped UNREPAIRED
 │                                      with a clear warning
 │                                      (wearBackOnTimeout, default on)
 └─ your cursor is restored (the only thing that ever moved is the piece)
```

The 4.2.1 lesson, updated for 4.4.0: a command sent in the SAME packet
batch as the held-item change repaired nothing (the ghost-item desync).
Manual mode therefore never sends - the repair is your key press, timed by
you. Semi and full mode send through the macro-key path with a 0.75 s gap
between the two sends: the first send may land as the ghost no-op, the
second one - against the settled sync - repairs, and the flow SKIPS it
when the first already worked. The watch still verifies the repair by the
durability itself: no drop, no re-equip-with-repair claim. Each send is
verified too (4.4.1): the mod's tick drain records the exact command it
sent, and when the posted macro press never lands in that record - some
OptiFine/5zig-style keybind patches eat it - the send goes out through the
identical chat-Enter packet directly. A macro key bound to a mouse button
cannot be pressed by the helper; the flow sends the same way instead of
waiting out a repair that could only come from you.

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
- uses the configured **repair slot** (default hotbar slot 3) while it is
  empty: the piece is swapped into THAT slot. When the slot holds an item,
  the LAST FREE hotbar slot stages instead and the item stays exactly where
  it is (4.4.2 - the flow never moves an existing hotbar item, before or
  after the repair). With NO free hotbar slot the request is refused with
  a clean chat line BEFORE anything is clicked - free one slot (or pick
  another repair slot with `/armorrepair slot N`) and try again.
- spam protection: presses are drained while a flow runs or the cooldown
  (1 s default) is active - a hammered key can never queue a burst.

## The repair modes

`/armorrepair mode manual|semi|full` (or the `mode` config key):

- **manual** - Y stages + holds; YOU repair (macro key or chat); the piece
  goes back on when the damage drops. The flow never sends a command.
- **semi** - Y stages + holds; the flow then sends `command` (default
  `/repair hand`) TWICE itself and the piece goes back on when the repair
  lands. If the first send already repaired the piece (the damage drops
  during the 0.75 s gap), the second send is skipped.
- **full** - like semi, plus the automatic trigger below.

All three wear the piece back the same verified way; the differences are
only who triggers the flow and who sends the command.

## Manual-mode profiling (the learned repair press)

In MANUAL mode the flow watches how YOU repair: the delay between the
piece being staged and your repair-key press (or your typed command) is
recorded as one exact sample per repair. With `manualProfile` (default
**on**, `/armorrepair profile on|off`), the NEXT manual repair replays
that learned press: the same command goes out automatically after the
learned delay - the median of the last 8 samples, clamped to 0.5-8 s, with
a second send after the gap when the first hits the ghost-item race.
Manual mode becomes slight-auto tuned to your own rhythm, and it keeps
adjusting with every repair (a slower fight today shifts tomorrow's
replay).

- **learning never stops**: with the option OFF nothing is replayed, but
every manual repair is still recorded - switching on later starts from
data it already has.
- the profile lives in `config/armorrepair-profile.cfg` (samples, sources,
replay success rate) and survives restarts and `/armorrepair reload`.
- `/armorrepair profile` shows the learned delay and your last samples;
`/armorrepair profile reset` forgets everything.
- semi and full are untouched - they already send the command by design.

## The client-side debug log

The mod keeps its own log exactly the way Minecraft keeps `latest.log`:
`logs/armorrepair-latest.log` for the running session and a gzipped
`logs/armorrepair-YYYY-MM-DD-N.log.gz` archive per game start (one archive
per launch - the history stays on disk). It records EVERYTHING, big to
tiny, ALWAYS - the `/armorrepair debug` switch only controls the console:

- every flow event: trigger source, the piece selection with the "why"
(all four pieces' durability at pick time), the staging slot decision,
every window click with its packet parameters, every verification and
poll result, every send, watch transitions, restore attempts and
re-clicks, the outcome and its duration;
- the PvP edge cases: a damage tick with the inventory open near a swap
(`PVP-EDGE`), a flow that ended with its inventory screen still open
(`INVENTORY_LEFT_OPEN`), every input-lock engage/release and 15 s
safety-valve firing, every screen open/close transition;
- every server chat line, every QoL intervention, every AimHelper and
config change, every command invocation.

`/armorrepair log` prints the path. When something feels wrong mid-fight,
the file has the whole story.

## The recovery sweep

A wear-back that did not land (the server dropped the clicks mid-fight, a
death reset the flow) used to strand the piece in the hotbar - press Y
again and the NEXT piece went out too ("multiple armor pieces are
unequipped during intense PvP"). Now the flow enqueues the stranded piece
and, the moment the brain is idle and the container is clickable, the
same verified swap re-equips it - bounded re-clicks, one piece at a time,
never while another flow runs, one "recovering: ..." warning per piece.
A piece the flow deliberately left in your hand (the hold-only endings)
never triggers the sweep.

## The automatic repair (full mode)

Fights are when you cannot watch durability bars, so the flow can start
itself: `autoRepairBelow` (default **30**) triggers it when the most damaged
worn piece falls under that remaining-durability percent. FULL mode only -
manual and semi never trigger themselves.

- a yellow chat hint names the piece and the slot BEFORE anything is
  swapped ("auto: chestplate (27% left) - swapping it into hotbar slot 3").
- everything else is the same flow: swap, hold, the double send, automatic
  re-equip (or the clear "re-equipped UNREPAIRED" warning on timeout).
- after an automatic run that ended WITHOUT a confirmed repair, the trigger
  backs off for `autoRetryTicks` (default 30 s) so a fight never turns into
  a swap/hold/timeout loop.
- set `autoRepairBelow: 0` for keybind-only repairs.

## The empty-bottle drop

Drinking a potion leaves an empty glass bottle in the hotbar slot. When you
are calm - no attacks, item uses or damage for two seconds - the mod holds
one bottle and drops it the way you would. Since 4.4.4 ONE op clears the
WHOLE hotbar: every slot that still holds a bottle is chained inside the
same op (select, drop, next slot; your held item is restored once at the
end), and each stack drops with the vanilla Ctrl+Q path - the packet mode
sends the C07 DROP_ALL_ITEMS packet, the exe mode posts one real Ctrl+Q
chord per stack (helper 4.2.0+; an older helper exe falls back to tapping
Q once per item, verified every tap). The whole-stack setting is
`dropWholeStack` (default on). Since 4.3.1 the drop is visible in game
and the chat stays quiet (the console logs it).

- only the bare bottle item is matched: **potions are never dropped** - a
  water bottle is a potion item, not a bottle.
- no inventory screen is opened and the held-item swap is verified before
  the drop: if you moved things mid-drop, the op aborts with nothing lost.
- off when you set `dropEmptyBottles: false`; one-item-per-op returns with
  `dropWholeStack: false`.

## The AimHelper

The standalone aim-assist feature ships inside this mod - one jar, no
second install. The aim behaviour is the original one, unchanged: toggle
key **G**, settings GUI key **H**, and while it is enabled the closest
living target inside the FOV and range (mobs, players or both) is aimed at
with the configured strength while you attack (or always, with
`requireClick` off). It only runs in-game: while any screen is open -
your inventory, a chest or any other container menu, chat - the assist
does nothing, the same way vanilla gates its own keybinds.

- **player ignore list**: `/aimhelper add <player-name>` - the assist will
  never target that player; `/aimhelper remove <player-name>` takes them
  off. `/aimhelper list` shows the list, `/aimhelper status` the summary.
- **persistence**: every setting, the enabled state and the ignore list
  live in `config/armorrepair.cfg` (category `aimhelper`) and survive
  restarts. The GUI's Apply button saves too.
- `/aimhelper on|off` enables or disables it (same as the G key).

## The BowHelper

The bow-boost helper (4.6.0): on a punch bow, an arrow that hits you while
you run forward knocks you forward - the boost. The helper automates the
FIRING side of that, nothing else. Draw the bow manually once and the
helper records the exact draw duration (`System.nanoTime` on the vanilla
use-item state's edges; interrupted cycles - a GUI, a death, an item
switch - are never recorded). Then, while the activation key (default
**Left Ctrl**, rebindable, hold-to-activate - never a toggle) stays held
together with a held bow, it repeats the recorded duration at your own
observed release-to-next-draw rhythm: the helper exe presses and releases
the REAL right mouse button for exactly the recorded time, and the vanilla
client runs its own use-item lifecycle and sends its own packets - the
same ones your physical click produces. Nothing else is touched: no yaw or
pitch change, no camera control, no target tracking, no packet the vanilla
client would not build itself. Every shot uses wherever you are looking at
that instant.

- **fresh** (default) repeats the most recent valid manual draw of the
  session; every new manual recording replaces it, faster or slower.
- **best** repeats the stored duration, persisted across world changes and
  restarts in the config. With no reliable client-side way to score the
  actual boost, Best currently stores the latest recording too - the boost
  evaluation is deliberately left out rather than guessed.
- A burst is always armed by one manual draw: the key alone never fires
  (Left Ctrl is also the sprint key - sprinting to the bow must never
  start shooting). Releasing the key, opening any GUI, switching away
  from the bow, running out of arrows, the bow about to break, dying or
  disconnecting stops the automation the same tick and releases the
  simulated button - nothing stays stuck, and your own bow works normally
  again immediately.
- The vanilla right-click cooldown is honored: the next automated shot
  never lands inside the 4-tick window. A helper exe older than 4.3.0
  (no mouse-button command) stops the helper with a clear chat line
  instead of guessing.
- `/bowhelper status|on|off|mode fresh|best|reset` - the status shows the
  latest recording, the stored best, the observed rhythm gap and the
  session counters. Every event lands in the client-side debug log under
  the `bow` tag.

## The flow input lock

v4.4.6, config `lockInputDuringFlow` (default ON) - the fix for the live
report "sometimes the inventory is left open for longer, AND sometimes the
armor is not equipped properly": in packet mode the flow's swaps used to
run on a VANILLA inventory screen, so your own input landed on the same
screen mid-swap - a digit key swapped a random slot, Q dropped the hovered
item, E/Esc closed the screen (the flow re-opened it - the "stays open
longer" loop), and a click picked up items mid-verification (the
verification saw a state it never produced and the wear-back failed).

While a packet-mode grab phase runs (the inventory open, the swap clicks,
the wear-back - a couple of seconds at most), your keyboard and mouse are
LOCKED, in three layers (each verified against the shipped Forge 1.8.9
bytecode):

- every inventory screen opened during a phase - the flow's OR yours -
  becomes a fully-locked twin: all keys dead, all clicks dead, ONLY Esc
  bails out (the flow's bounded reopen attempts take over from there);
- in-game mouse events are canceled - Forge 1.8.9 skips the WHOLE vanilla
  mouse processing for a canceled event, so attack/use/pick never fire;
- all keys are force-unpressed every tick - movement and the Q item drop
  are polled in the world tick which runs BEFORE the next input loop, so
  they never start.

The send/watch phases (no screen - the repair command goes out, the flow
waits for the damage to drop) never lock: you play, fight and aim through
them, and the AimHelper stands down only while the lock actually holds.
The exe mode keeps its own announced-key guard. A hard valve releases the
input after 15 s no matter what (you are never frozen by a stuck flow),
and the lock never carries across a world change.

## Input QoL

Three small guards around the vanilla input paths, all on by default and
switchable with `/armorrepair qol chat|chests|cinematic on|off`:

- **double-tap chat** (`doubleTapChat`): the chat opens on the SECOND T
  press inside a short window - a single accidental press mid-fight opens
  nothing. The slash key, clickable command links and every other chat
  source keep working on the first press.
- **double-click chests** (`doubleTapChests`): chests, trapped chests and
  ender chests open on the SECOND right-click inside the window - an
  accidental right-click while PvPing can never expose your chest
  inventory. Sneak-clicks (placing blocks against a chest) work on the
  first click, and holding the button never counts.
- **cinematic camera block** (`blockCinematic`): the cinematic (smooth)
  camera is forced back off the moment anything turns it on - the
  smooth-camera key and other mods included. Set it false when you actually
  want cinematic mode.

## The repair macro key

Default **TAB**, rebindable under Options > Controls > Armor Repair (the
same category). A real press sends the configured command (`command`,
default `/repair hand`) IMMEDIATELY, exactly like typing it into the chat
and pressing Enter: same packet (`C01PacketChatMessage`), built by the same
vanilla code path (Forge's `GuiScreen.sendChatMessage`), with the command
in your chat up-arrow history. No chat screen is opened, nothing is typed,
nothing can be mis-typed or duplicated. In manual mode the press is yours
(while YOU hold the piece); in semi/full mode the flow taps this same key
itself through the helper exe, twice - and each tap is verified: when the
press does not land (a keybind patch eating it, a mouse-bound key), the
command goes out through the identical chat-Enter packet directly.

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
| `mode` | show or switch the repair mode: `manual` / `semi` / `full` (persisted) |
| `qol` | show or toggle the input QoL guards: `chat`, `chests`, `cinematic` (persisted) |
| `profile [on\|off\|reset]` | the manual-mode profiling: show the learned delay/samples/replay rate, toggle the replay, or forget everything (persisted) |
| `log` | print the path of the client-side debug log (`logs/armorrepair-latest.log` + the dated `.gz` history) |
| `debug [on\|off]` | toggle the verbose console narrative (default off, persisted) |
| `safety [on\|off]` | toggle the double-press requirement (default on, persisted) |
| `on` / `off` | enable/disable the keybind and `/armorrepair repair` |
| `test` | one narrated diagnostic flow with a PASS/FAIL verdict (a server permission denial counts as PASS - it proves the chain works) |
| `diagnose` | cursor-only diagnostic: moves the REAL Windows cursor to the helmet slot and reports the whole coordinate chain in the log under `[AR-DIAG]` - NEVER presses a digit, swaps an item or sends a command (nothing can be repaired or moved) |
| `reload` | re-read `config/armorrepair.cfg` |
| `restart` | restart the helper exe |

`/aimhelper` (the aim assist): `add` / `remove <player-name>` (ignore
list), `list`, `on` / `off`, `status`.

`/bowhelper` (the bow helper): `status` (default), `on` / `off`,
`mode fresh|best`, `reset` (forget every recording). The activation key
itself is the rebindable "Bow Helper" keybind (default Left Ctrl) under
Options > Controls > Armor Repair.

## Config

`config/armorrepair.cfg` - everything is documented in the file itself and
shown by `/armorrepair status`. Highlights:

| key | default | meaning |
| --- | --- | --- |
| `inputMode` | `exe` | `exe` = external helper (recommended), `packet` = legacy |
| `mode` | `manual` | the repair mode: `manual`, `semi` (double send) or `full` (auto trigger + double send) |
| `command` | `/repair hand` | the command the macro key press sends (semi/full: sent twice by the flow) |
| `cooldownTicks` | `20` | anti-spam cooldown after every flow |
| `requireDoublePress` | `true` | the repair key must be pressed twice (safety) |
| `repairSlot` | `3` | the hotbar slot the repair flow uses (1-9; used while empty, otherwise the last free slot stages) |
| `repairWaitTicks` | `200` | how long the wear-back watch waits (10 s) |
| `wearBackOnTimeout` | `true` | re-equip unrepaired on timeout (with a warning) |
| `autoRepairBelow` | `30` | auto-trigger the flow under this durability percent (full mode; 0 = off) |
| `autoRetryTicks` | `600` | backoff after an auto run without a confirmed repair |
| `dropEmptyBottles` | `true` | hold-and-drop empty potion bottles when you are calm |
| `dropWholeStack` | `true` | drop the WHOLE bottle stack per slot (the vanilla Ctrl+Q path), chain every bottle slot in one op |
| `guardInput` | `true` | block your clicks/keys on the flow's screens |
| `lockInputDuringFlow` | `true` | lock your keyboard/mouse while a packet-mode grab phase runs |
| `doubleTapChat` | `true` | the chat opens on the second T press |
| `doubleTapChests` | `true` | chests/ender chests open on the second right-click |
| `blockCinematic` | `true` | the cinematic camera is forced off whenever something turns it on |
| `debug` | `false` | verbose console narrative (`/armorrepair debug` toggles) |
| `guiAssist` | `true` | packet-mode only: open the inventory screen around clicks |

The `aimhelper` category holds the aim assist (strength, distance, FOV,
mob/player targeting, smooth aim, `enabled`, `ignoredPlayers`) - all also
reachable through the GUI (H) and `/aimhelper`.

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
bash headless/run.sh                # headless END-TO-END test (378 checks:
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
