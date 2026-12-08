# Architecture

ArmorRepair is a client-side Forge 1.8.9 mod that moves ONE equipped armor
piece per keypress into an empty hotbar slot and holds it there for the
player to repair by hand (v4.2.2 hold-only flow; the 4.2.1 automatic
command stage is gone). This document describes how the pieces fit
together; the postmortems and hard facts behind the design live in
[ENGINEERING_LOG.md](ENGINEERING_LOG.md).

```
net.zaminmc.armorrepair
 ├─ ArmorRepair            @Mod entry: config, keybind, helper startup, shutdown hook
 ├─ ArmorRepairHandler     the Forge adapter: tick pump, snapshot builder, output adapter,
 │                         GuiOpenEvent guarded-screen swap
 ├─ RepairKeybind          the "repair armor" keybind (default Y) + spam drain +
 │                         double-press safety (requireDoublePress)
 ├─ ArmorRepairCommand     /armorrepair (status|repair|debug|safety|on|off|test|reload|restart)
 ├─ ArmorRepairConfig      config/armorrepair.cfg
 ├─ RepairBrain            PURE state machine (no Minecraft imports, unit-testable)
 ├─ bow/                   the BowHelper (v4.6.0): BowHelper = PURE draw-record/replay
 │                         engine (no Minecraft imports), BowHandler = the Forge adapter
 │                         + the production BowPort (MBTN through the exe),
 │                         BowHelperCommand = /bowhelper (status|on|off|mode|reset)
 └─ helper/
     ├─ NativeFlow         the exe-driven flow - PURE ENGINE, no Minecraft imports
     ├─ GamePort           the seam: every state read the flow needs
     ├─ McPort             GamePort against the live client (reflection + client-thread hops)
     ├─ HelperLink         the seam: every exe command the flow issues
     ├─ BridgeLink         HelperLink onto the HelperBridge process protocol
     ├─ HelperBridge       owns the exe process: unpack, spawn, line protocol, heartbeat
     ├─ GuardedScreens     GuardedInventory / GuardedChat - the flow's own screens
     ├─ InputGuard         the announcement gate that separates flow input from player input
     └─ WinKeys            LWJGL keycode <-> Windows VK mapping (both directions)
headless/                        (NOT in the jar - the end-to-end test rig)
 ├─ WinPump                the OS/LWJGL input layer: message queue,
 │                         PeekMessage/TranslateMessage pump, WindowsKeyboard
 │                         retained-event merge + per-VK dedup
 ├─ SimGame                faithful vanilla-1.8.9-mechanics simulator (implements GamePort)
 ├─ SimLink                the fake exe (implements HelperLink) + fault injection
 ├─ HeadlessTest           50+ scenarios / 567 checks driving the REAL NativeFlow
 │                         and the REAL BowHelper engine
 └─ run.sh                 compile + run (also runs in CI on every push)
native/
 ├─ ArmorRepairHelper.c    the helper exe source (protocol v4)
 ├─ protocol_test.sh       protocol regression test (Linux mock build)
 └─ README.md              build instructions
```

## The two input modes

The SAME `RepairBrain` state machine plans every repair. What differs is who
performs the game-visible actions:

| | `exe` mode (default) | `packet` mode (fallback) |
| --- | --- | --- |
| swaps | real digit key over a verified hover -> vanilla `checkHotbarKeys` sends the mode-2 click | `PlayerControllerMP.windowClick(0, slot, hotbar, 2)` |
| held item | real digit key -> vanilla `runTick` sends C09 | `inventory.currentItem` + C09 packet |
| command | real macro key press(es) (TAB; semi/full send twice) -> the mod's chat-Enter mirror sends C01, each send verified (MacroSend marker); a press that does not land is replaced by the identical direct C01 | `sendChatMessage` |
| inventory screen | real inventory key press (E) -> vanilla `runTick` opens C16 + GuiInventory; E again closes through `GuiContainer.keyTyped` (C0D) | C16 + GuiInventory (guiAssist) |
| chat screen | never opened since v4.2.0 - the macro key press needs no screen (vanilla only ticks keybinds with no screen up) | (packet mode never opens chat) |
| who builds packets | the vanilla client, always | the mod, through vanilla controller calls |

`exe` exists because the server owner wants every action to look exactly
like a player - the mod is ONLY the coordinator: it reads state, plans,
tells the helper what to do and verifies every step. `packet` stays as the
emergency fallback (non-Windows, antivirus quarantine).

## RepairBrain - the pure state machine

`RepairBrain` has **no Minecraft imports**. Every tick it receives an
immutable `Snapshot` (player state, hotbar/main/armor item views, chat
lines, screen flags) and issues player-like actions through the `Output`
interface. This is what makes it testable headless against a real dedicated
server (the test rig feeds it protocol-level snapshots).

States: `IDLE -> MOVE -> VERIFY_MOVE -> COMMAND -> WAIT_REPLY ->
VERIFY_REPAIR -> RESTORE -> IDLE`, plus `PAUSED` (foreign container open)
and `NATIVE` (an exe flow is running; the brain only guards a 60 s cap).

### v4 manual triggering

There is no scan loop. `requestManualRepair(snapshot, out, test)` is the
single entry point (keybind and `/armorrepair repair` both arrive here):

1. refuse with a reason code when busy / cooling down / disabled / a
   container is open / the player is gone - every code maps to a clean
   one-line chat message ("no empty hotbar slot - free one slot to repair"),
   except `busy`/`cooldown` which stay silent (spam protection);
2. pick the piece: lowest remaining durability in percent, ties by largest
   absolute damage, 100% pieces never selected;
3. pick the staging slot: the first EMPTY hotbar slot whose keybind is a
   keyboard key (the helper presses that digit; mouse-bound slots are
   skipped with a reason);
4. hand the flow to `startNativeFlow(...)` (exe mode) or run the packet
   state machine.

A request that arrives while a screen is open is queued for up to 3 s
(screens usually close within ticks of a sent command) instead of failing.

### The one inviolable rule

The armor is ONLY ever swapped with a hotbar slot that is EMPTY in the
server-synced view. Vanilla mode-2 swaps with a non-empty slot relocate
items through `InventoryPlayer.getFirstEmptyStack` (hotbar first) - that is
the v1.x "my sword jumped to another slot" bug. Armor <-> empty hotbar slot
is a pure two-way exchange: nothing else can move. When no empty slot
exists, the request is refused BEFORE anything is clicked.

## NativeFlow - the pure exe-driven flow

`NativeFlow` runs on a single background executor
(`ArmorRepair-Native`) while the brain waits in `NATIVE`. It has **no
Minecraft imports**: every state read goes through the `GamePort` seam
(production: `McPort`; the headless test: `SimGame`) and every action goes
through `HelperLink` (production: `BridgeLink` -> `HelperBridge`; the test:
`SimLink`). The flow logic is therefore exactly the code that ships in the
jar AND exactly the code the headless test verifies. Phases:

- **A - armor to hotbar**: exe presses the inventory key (vanilla E path
  opens the screen), aim the cursor at the armor slot, VERIFY the hover,
  press the digit, wait for the piece to land in the staging slot (with
  misfire diagnosis on timeout), exe presses the inventory key again
  (vanilla close path).
- **B - select + command**: digit key (hotbar select, no screen open),
  then in semi/full mode the flow sends the repair command TWICE with a
  0.75 s gap (the second send catches the ghost-item race; it is skipped
  when the first already repaired - the damage poll runs during the gap).
  Each send is a real macro key press (the LIVE binding through
  `GamePort.macroKeyVk`) whose exact-string landing is verified through
  the MacroSend marker; a press that does not land within 450 ms is
  replaced by the port's direct chat-Enter mirror (the identical C01; the
  drain suppression window closes the double-send race), a foreign or
  changed command aborts the flow unconfirmed, and a mouse-bound macro
  key sends directly instead of stalling the flow.
- **C - confirm**: poll the server reply queue (success regex / permission
  denial / failure markers) and the synced durability; timeout = rollback.
- **D - restore (v4.6.0 right-click wear-back)**: the piece is selected in
  the staging slot (digit key) and the helper presses and releases the
  REAL right mouse button (MBTN) - vanilla ItemArmor.onItemRightClick
  equips onto the empty armor slot, no inventory screen at all. The fast
  path only runs in-game, only onto an EMPTY armor slot and only over a
  safe crosshair (an entity or an activatable block would consume the
  click - `GamePort.crosshairSafeForUse` reads the ray); one retry with a
  full re-check, and on any refusal or failed verification the verified
  inventory swap (below) carries the restore from the same clean state.
- **D (fallback) - inventory restore**: the same verified swap, reversed;
  one re-press retry if the digit goes missing.
- **E - finish**: select the splash healing potion (or the original slot).

Every exit path funnels through `cleanupQuietly()`: guard down, cursor
restored (`MREST`), and any screen the flow has open closed through the
exe (the mod-side close only runs when the helper is dead).

### /armorrepair diagnose - the cursor-only diagnostic (v4.3.0)

`DiagnoseFlow` runs on the SAME single native executor (it can never
interleave with a repair flow) and executes the repair flow's exact
coordinate pipeline against the helmet slot (container slot 5): real
inventory key open, live-geometry aim, real cursor move with readback,
`GuiContainer.theSlot` poll, verdict - then cursor restore and a real
key close. It has NO digit-press code path at all (the only keys it sends
are the inventory open/close), nothing is swapped, no command is sent,
and the flow guard/cleanup/cancellation discipline is reused so no input
guard is ever left active. Every step logs under `[AR-DIAG]` at INFO
level: the computed target, the helper's cursor readback (actual +
physical), the full Minecraft-side snapshot (mc version, screen class,
window id, requested slot, expected item, gui scale, GuiScreen dims,
ScaledResolution dims, LWJGL display dims, LWJGL mouse position, live
guiLeft/guiTop, slot center) and which layer disagreed on failure (the
helper moved the cursor elsewhere / the target maps to no slot / LWJGL
sees the right point but theSlot names another slot). The repair flow
itself logs the same records per hover attempt - INFO during
`/armorrepair test` and for every verify failure, debug otherwise.

### The verified hover (the core safety property)

The digit key swaps THE HOVERED slot. Therefore nothing may be pressed
unless the game itself confirms the intended slot as hovered:

1. compute the target from the LIVE open screen: `Slot.xDisplayPosition`
   + the container's OWN `guiLeft`/`guiTop` fields, read reflectively
   from the screen instance (`field_147003_i`/`field_147009_r`) - NEVER
   re-derived from `(width - 176) / 2`, because 1.8.9's
   `InventoryEffectRenderer` re-anchors the whole container to
   `160 + (width - xSize - 200) / 2` while ANY potion effect is active
   (the 4.2.0-14 postmortem in ENGINEERING_LOG.md); converted to screen
   pixels with the helper's window rect (shared
   `NativeFlow.computeHoverTarget` - the diagnose flow uses the same
   math);
2. `MHOVER x y` - a real `SendInput` cursor move; the helper now VERIFIES
   its own arrival by reading the cursor back (`GetCursorPos` +
   `GetPhysicalCursorPos`) and refuses the move (`ERR MOVE`) when the
   physical cursor did not reach the requested point;
3. poll `GuiContainer.theSlot` until its `slotNumber` equals the armor slot;
   up to two attempts within the budget, then **hard abort** - "nothing was
   pressed, nothing was moved";
4. announce the digit to the `InputGuard` and post it;
5. after the press, verify the swap landed; a foreign item in the staging
   slot means the player's cursor moved between verify and press - the flow
   reports exactly how to undo it by hand (the armor never left the body).

### The exe opens the screens (and the guard survives it)

v4.1.0 made the split strict: the mod never calls `displayGuiScreen` or
`closeScreen` for a flow. The helper presses the player's REAL keybinds -
the inventory key to open (the vanilla `runTick` path sends C16 and opens
the screen itself), the inventory key again to close (the vanilla
`GuiContainer.keyTyped` path, C0D), and since v4.2.0 the repair-macro key
for the command send (no screen involved). The click/key guard survives
through `GuiOpenEvent`: while a flow is active,
`ArmorRepairHandler.onGuiOpen` replaces the about-to-open vanilla
`GuiInventory` with its guarded twin, so the screen the exe just opened is
click-dead for the player while only announced keys pass. When no flow
runs, the event handler does nothing - the player's own screens are never
touched. A mouse-bound inventory keybind is refused with a clean message
before anything is pressed; a mouse-bound MACRO keybind cannot be pressed
at all, so its send goes out through the direct chat-Enter mirror instead.

## GuardedScreens + InputGuard - click safety

While a flow runs, the screens it caused are guarded (the exe opens them
with real keys; `GuiOpenEvent` swaps in the guarded twins - see above):

- `GuardedInventory`: `mouseClicked` / `mouseClickMove` / `mouseReleased`
  are no-ops (the flow never clicks - it hovers and presses digits), and
  `keyTyped` passes ONLY the inventory key / Esc (close, always allowed -
  the panic button) and keys the flow announced. A stray Q (drop on the
  hovered slot) or a digit (swap a random slot) can never land.
- `InputGuard` is the announcement gate: before posting a key, the flow
  announces it (with a short validity window); the guarded screen consumes
  the announcement when the input arrives. Announcement - not content
  filtering - is what makes it safe: a helper-posted digit and a
  player-pressed digit are identical at event level, only the announcement
  tells them apart. (The guarded chat screen is gone since v4.2.0: the
  macro key press happens with NO screen open, so there is nothing to
  guard and nothing the player's typing could corrupt - the exact-string
  MacroSend check replaced the read-back.)

`guardInput=false` turns both screens into vanilla pass-throughs.

## BowHelper - the bow-boost helper (v4.6.0)

`net.zaminmc.armorrepair.bow` follows the same pure-engine/port split: the
`BowHelper` engine has no Minecraft imports - every read comes through the
`BowPort` seam, every action goes out through it. It watches the vanilla
use-item state's edges to record MANUAL bow draw durations (nanotime; an
interrupted cycle is never recorded), and after a manual release it is
ARMED for a short window: while the activation keybind (default Left Ctrl,
hold-to-activate) stays held together with a held bow, it repeats the
recorded duration - `mouseRightDown` / `mouseRightUp` are the helper exe's
MBTN (a real SendInput event), the vanilla use-item lifecycle runs
untouched and sends its own packets. The engine never touches yaw, pitch,
camera or packets; the key alone never fires (Left Ctrl is also the sprint
key, so a burst is always armed by a manual draw); any condition drop (key,
GUI, bow, arrows, death, world) releases the simulated button the same
tick - an UP always succeeds at the exe level, so nothing stays stuck.
`fresh` repeats the latest recording (session), `best` repeats the stored
duration (persisted in the config; with no reliable client-side boost
evaluation it currently stores the latest recording - the evaluation is
deliberately out of scope). The vanilla right-click cooldown (4 ticks) is
honored in the shot cadence. The headless scenarios drive the real engine
against the simulator's bow model (a player click and the helper's MBTN
land in the same `mouseButtonEvent`, so the sim cannot tell them apart -
exactly like vanilla).

## The helper exe

See [HELPER_PROTOCOL.md](HELPER_PROTOCOL.md) for the line protocol and
[../native/README.md](../native/README.md) for builds. Key properties:

- owned by the mod: unpacked from the jar into the mod's config folder
  (`<gameDir>/config/armorrepair/ArmorRepairHelper.exe`, v4.1.0 - a temp
  dir hid it from users and disk cleanup), spawned with the JVM pid,
  killed by three independent mechanisms (shutdown hook + QUIT, stdin EOF,
  process-handle watcher in the exe);
- keyboard input only ever goes to the Minecraft window (pid + `LWJGL`
  window class); mouse moves only ever go to screen coordinates inside the
  Minecraft window rect and never outside the virtual desktop;
- DPI awareness is matched to the Minecraft process so coordinates live in
  one pixel space.

## Handler wiring

`ArmorRepairHandler` is the only class that touches Minecraft and the brain
at the same time:

- `onClientTick` (phase END): keybind poll, finished-result application,
  snapshot build, `brain.tick`;
- `onChatReceived`: captures server lines into both the brain's reply list
  and `NativeFlow.REPLY_QUEUE`;
- the `OutputAdapter` implements the brain's `Output` with the vanilla
  controller calls (packet mode) and starts/cancels `NativeFlow` (exe mode);
- world/player changes abort any running flow and cancel the exe flow.

## Commit / release flow

`develop` is the working branch. Every push cuts a numbered dev prerelease
(`armorrepair-1.8.9-N`) through `.github/workflows/release.yml` - see the
workflow header for the ledger/orphan-tag/skip rules. `main` is reserved
for stable releases. Commit style: short imperative sentence-case subjects
with a body explaining the WHY (LuckPerms style), authored as Abasing.
