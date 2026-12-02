# Architecture

ArmorRepair is a client-side Forge 1.8.9 mod that repairs ONE equipped armor
piece per keypress through the server's repair command. This document
describes how the pieces fit together; the postmortems and hard facts behind
the design live in [ENGINEERING_LOG.md](ENGINEERING_LOG.md).

```
net.zaminmc.armorrepair
 ├─ ArmorRepair            @Mod entry: config, keybind, helper startup, shutdown hook
 ├─ ArmorRepairHandler     the Forge adapter: tick pump, snapshot builder, output adapter
 ├─ RepairKeybind          the "repair armor" keybind (default R) + spam drain
 ├─ ArmorRepairCommand     /armorrepair (status|repair|debug|on|off|test|reload|restart)
 ├─ ArmorRepairConfig      config/armorrepair.cfg
 ├─ RepairBrain            PURE state machine (no Minecraft imports, unit-testable)
 └─ helper/
     ├─ HelperBridge       owns the exe process: unpack, spawn, line protocol, heartbeat
     ├─ NativeFlow         the exe-driven flow (runs on the ArmorRepair-Native executor)
     ├─ GuardedScreens     GuardedInventory / GuardedChat - the flow's own screens
     ├─ InputGuard         the announcement gate that separates flow input from player input
     └─ WinKeys            LWJGL keycode <-> Windows VK mapping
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
| command | real WM_CHAR typing + Enter -> vanilla GuiChat sends C01 | `sendChatMessage` |
| inventory screen | C16 + `displayGuiScreen(GuardedInventory)` (identical packets to the E key) | C16 + GuiInventory (guiAssist) |
| who builds packets | the vanilla client, always | the mod, through vanilla controller calls |

`exe` exists because the server owner wants every action to look exactly
like a player. `packet` stays as the emergency fallback (non-Windows,
antivirus quarantine) and is also the mode the headless test rig drives.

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

## NativeFlow - the exe-driven flow

`NativeFlow` runs on a single background executor
(`ArmorRepair-Native`) while the brain waits in `NATIVE`. Everything the
flow does to the game is either a READ (screens, inventory, `theSlot`) or a
command to the helper exe. Phases:

- **A - armor to hotbar**: open the guarded inventory, aim the cursor at the
  armor slot, VERIFY the hover, press the digit, wait for the piece to land
  in the staging slot (with misfire diagnosis on timeout), close.
- **B - select + command**: digit key (hotbar select, no screen open), open
  the guarded chat, type the command, READ BACK the input field, Enter.
- **C - confirm**: poll the server reply queue (success regex / permission
  denial / failure markers) and the synced durability; timeout = rollback.
- **D - restore**: the same verified swap, reversed; one re-press retry if
  the digit goes missing.
- **E - finish**: select the splash healing potion (or the original slot).

Every exit path funnels through `cleanupQuietly()`: guard down, cursor
restored (`MREST`), and any screen the FLOW opened closed (never a screen
the player opened - those are never the guarded classes).

### The verified hover (the core safety property)

The digit key swaps THE HOVERED slot. Therefore nothing may be pressed
unless the game itself confirms the intended slot as hovered:

1. compute the target from the LIVE open screen: `Slot.xDisplayPosition` +
   the exact `guiLeft = (width - 176) / 2` arithmetic `GuiContainer.initGui`
   uses (never a hardcoded layout), converted to screen pixels with the
   helper's window rect;
2. `MHOVER x y` - a real `SendInput` cursor move;
3. poll `GuiContainer.theSlot` until its `slotNumber` equals the armor slot;
   up to two attempts within the budget, then **hard abort** - "nothing was
   pressed, nothing was moved";
4. announce the digit to the `InputGuard` and post it;
5. after the press, verify the swap landed; a foreign item in the staging
   slot means the player's cursor moved between verify and press - the flow
   reports exactly how to undo it by hand (the armor never left the body).

### Why the mod opens the screens itself

The vanilla E key path is `C16PacketClientStatus(OPEN_INVENTORY)` +
`displayGuiScreen(new GuiInventory)` (verified in the decompiled `runTick`).
The mod performs the same two calls with a `GuardedInventory` - bit-identical
on the wire, plus three wins: the screen class is ours (click safety), the
inventory keybind no longer needs to be keyboard-bound, and there is one
less key-press round trip. The swap digits, hover, typing and Enter remain
REAL input.

## GuardedScreens + InputGuard - click safety

While a flow runs, its screens belong to the flow:

- `GuardedInventory`: `mouseClicked` / `mouseClickMove` / `mouseReleased`
  are no-ops (the flow never clicks - it hovers and presses digits), and
  `keyTyped` passes ONLY the inventory key / Esc (close, always allowed -
  the panic button) and keys the flow announced. A stray Q (drop on the
  hovered slot) or a digit (swap a random slot) can never land.
- `GuardedChat`: only the announced command characters and the Enter pass;
  the command line cannot be corrupted by player typing.
- `InputGuard` is the announcement gate: before posting a key or typing a
  char, the flow announces it (with a short validity window); the guarded
  screen consumes the announcement when the input arrives. Announcement -
  not content filtering - is what makes it safe: a helper-posted digit and
  a player-pressed digit are identical at event level, only the
  announcement tells them apart.

`guardInput=false` turns both screens into vanilla pass-throughs.

## The helper exe

See [HELPER_PROTOCOL.md](HELPER_PROTOCOL.md) for the line protocol and
[../native/README.md](../native/README.md) for builds. Key properties:

- owned by the mod: unpacked from the jar to a temp dir, spawned with the
  JVM pid, killed by three independent mechanisms (shutdown hook + QUIT,
  stdin EOF, process-handle watcher in the exe);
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
