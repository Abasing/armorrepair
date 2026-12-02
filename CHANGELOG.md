# Changelog

All notable changes to ArmorRepair are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/) with a version per release.

## [4.0.0] - unreleased

Manual repairs, verified hovers, click safety, automated dev releases.
Behavior change: the automatic durability scan is GONE - every repair is a
deliberate keypress.

### Added

- **Repair keybind** (default R, rebindable): one press = one repair flow on
  the most damaged equipped piece (lowest remaining durability in percent,
  ties broken by largest absolute damage; 100% pieces are never touched).
  `/armorrepair repair` triggers the same flow from chat.
- **Spam protection**: the keybind drains queued presses, and a short
  cooldown (`cooldownTicks`, default 1 s) runs after every flow. A hammered
  or held key can never queue a burst of flows.
- **Verified hovers (exe mode)**: the flow aims the cursor at the armor slot
  anchored to the LIVE slot positions of the open inventory and refuses to
  press the digit key unless the game itself confirms the armor slot as
  hovered (`GuiContainer.theSlot`). An unverified hover aborts with nothing
  pressed. A swap that lands on the wrong slot is detected and reported with
  exact undo instructions.
- **Click safety** (`guardInput`, default on): while a flow has its screens
  open, the player's mouse buttons are dead and their keys are swallowed
  (Esc and the inventory key always work). The flow's own keys pass through
  an announcement mechanism (`InputGuard`). Screens the player opens
  themselves are never touched.
- **Command read-back (exe mode)**: the typed repair command is verified
  against the chat input field before Enter is pressed; a corrupted or lost
  line is never sent to the server.
- **Cursor courtesy (exe mode)**: the player's cursor position is saved
  before the first hover and restored on every exit path.
- **Helper protocol v4**: `MHOVER` moves the cursor with a real `SendInput`
  absolute move (screen coordinates, virtual-desktop aware) instead of
  posting `WM_MOUSEMOVE`; new `MSAVE`/`MREST` save/restore the cursor;
  unused commands dropped (`MCLICK`, `MKEYDOWN`, `MKEYUP`). The helper
  source and a protocol regression test live in `native/`.
- **Automated dev releases**: every push to `develop` cuts a numbered
  prerelease (`armorrepair-1.8.9-N`) with auto-generated notes, built on
  Java 8 in CI. Pull requests get a validation build with the protocol test
  and a mingw compile check.
- **Engineering documentation**: `docs/` (architecture, helper protocol,
  toolchain, engineering log) so the knowledge survives environment resets.
- `/armorrepair debug [on|off]` - toggle the verbose console narrative at
  runtime (persisted). Default off.

### Changed

- The mod opens the inventory/chat screens itself (C16 + `displayGuiScreen`,
  packet-identical to the vanilla E/T path) instead of pressing E/T - this
  installs the guarded screen classes and removes the keybind-mapping
  dependency. The swap digits, the hover and the chat typing remain REAL
  input through the helper exe.

### Removed

- The automatic durability scan, threshold, per-slot cooldowns, failure
  counters and auto-pause (and their config keys: `thresholdPercent`,
  `checkIntervalTicks`, `retryCooldownTicks`, `maxConsecutiveFailures`,
  `autoResumeTicks`, `assumedRepairedTicks`).
- The v2.x full-hotbar stash dance: an empty hotbar slot is now required and
  a missing one is refused with a clean chat line before anything is
  clicked.

### Fixed

- **The 3.0.0 hover bug** (live SkyPVP postmortem): the helper was posted
  WM_MOUSEMOVE with client coordinates while the mod computed the target in
  screen coordinates - the hover landed a full window-origin away, deep in
  the main inventory grid. Worse, posted mouse moves never moved the GUI
  cursor at all (LWJGL2 kept reporting the slot under the player's REAL
  cursor), and the old flow pressed the digit key anyway ("continuing
  carefully") - which swapped whatever the player's cursor hovered and is
  exactly how inventory items ended up in the hotbar. Fixed on all three
  levels: real `SendInput` cursor moves, slot-anchored targets recomputed
  per attempt, and hard aborts instead of warnings.

## [3.0.0] - 2026-12-02

External-helper input architecture (Abaser-style), splash potion selection,
5 ms state-aware polling, clean chat.

### Added

- The **ArmorRepairHelper exe** (bundled, owned, auto-killed): performs
  every game-visible input by posting real window messages; the vanilla
  client builds and sends every packet itself. Lifecycle guaranteed by JVM
  shutdown hook + stdin EOF + a process-handle watcher in the exe.
- `inputMode` config (`exe` default, `packet` legacy fallback).
- After a successful repair the first **hotbar splash potion of healing** is
  selected (`preferHealPotion`), falling back to the previously held slot.
- Minimal colored chat one-liners; the full narrative moves to the console
  (`echoToChat` default false).
- `/armorrepair restart` to restart the helper exe.

### Changed

- The repair flow polls game state every 5 ms instead of fixed tick waits -
  the armor-off window drops to roughly 300-600 ms.
- Verified against the shipped LWJGL 2.9.4 sources: posted keys carry
  proper scancodes and arrive with the exact LWJGL keycodes a physical
  press produces.

## [2.2.0] - 2026-12-02

Hardened swap verification. 358/358 automated checks (186 logic + 172
against a real Forge 1.8.9 dedicated server).

## [2.1.0] - 2026-12-01

`/armorrepair test` - one narrated diagnostic flow with a PASS/FAIL verdict
(a server permission denial counts as PASS). 306/306 checks.

## [2.0.0] - 2026-12-01

The safe-swap rewrite: armor only ever swaps with a hotbar slot that is
EMPTY in the server-synced view (vanilla mode-2 swaps with a non-empty slot
relocate items via `getFirstEmptyStack` - the "my sword jumped to another
slot" bug). Rollback only undoes steps that actually applied. 215/215
checks.

## [1.3.0] - 2026-12-02

Reply-pattern matching made configurable (`successPattern` /
`failurePatterns`) after a live server replied with an unexpected line.

## [1.2.0] - 2026-12-01

End-to-end test rig against a real local Forge 1.8.9 dedicated server
(hand-written protocol-47 client driving the shipped RepairBrain classes).
266/266 checks.

## [1.1.0] - 2026-11-30

Repair confirmation no longer trusts the local prediction: success requires
the server's synced view (chat reply or durability sync). 47/47 checks.

## [1.0.0] - 2026-11-30

Initial release: durability scan, threshold, packet-mode swaps, `/repairarmor`
command.
