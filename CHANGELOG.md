# Changelog

All notable changes to ArmorRepair are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/) with a version per release.

## [4.6.0]

### Added

- **the BowHelper** - the bow-boost helper (`/bowhelper`, activation key
  default Left Ctrl, rebindable): draw the bow manually once and the exact
  draw duration is recorded (nanotime on the vanilla use-item edges); while
  the activation key stays physically held together with a held bow, the
  recorded duration is repeated automatically at the player's own observed
  release-to-next-draw rhythm - the helper exe presses and releases the
  REAL right mouse button and the vanilla client sends its own packets.
  The camera, the aim and the bow state are never touched; every burst is
  armed by one manual draw (the key alone never fires - Left Ctrl is also
  the sprint key); releasing the key, a GUI, an item switch, empty arrows,
  a bow about to break, death or disconnect stops the automation the same
  tick and releases the simulated button. `fresh` repeats the latest
  recording; `best` repeats the stored one, persisted across restarts
  (with no reliable client-side boost evaluation, Best currently stores
  the latest recording - the evaluation is deliberately out of scope).

### Changed

- **the wear-back is a right-click now**: after the repair, the piece is
  selected in the repair slot and the helper presses and releases the REAL
  right mouse button - vanilla equips the armor onto the empty slot (the
  exact C08 a player's own right-click sends). No inventory screen, no
  hover, no cursor move in the restore phase, so the whole "inventory left
  open mid-fight" class of failures is gone from it. The verified
  inventory swap stays as the automatic fallback: a same-id spare already
  in the armor slot (the equip would be a vanilla no-op), a chest/door/
  entity under the crosshair (the click would be consumed), a refused
  click or a helper older than 4.3.0 - each falls back cleanly.
- **the helper protocol gained `MBTN <L|R|M> <1|0>`** (helper build 4.3.0,
  rebuilt and shipped in the jar): mouse button press/release as a real
  SendInput event. A DOWN requires the Minecraft window to be the
  foreground window (ERR FOCUS - a click must never land in another app
  the user alt-tabbed into); the UP always succeeds so a held button can
  never stay stuck.

## [4.5.0]

### Added

- **the client-side debug log** (the "really bad issues" evidence file):
  the mod now keeps its OWN log the way Minecraft keeps `latest.log` -
  `logs/armorrepair-latest.log` for the running session and a gzipped
  `logs/armorrepair-YYYY-MM-DD-N.log.gz` archive per game start, so the
  full history of every session stays on disk. It records EVERYTHING, big
  to tiny, ALWAYS (the `/armorrepair debug` switch only controls the
  console): every flow event with its trigger source, the piece selection
  WITH the "why" (all four pieces' durability at pick time), the staging
  slot decision, every window click with its packet parameters, every
  verification and poll result, every send, watch transitions, restore
  attempts and re-clicks, the outcome and its duration. On top of the flow
  narrative it logs the exact edge cases this file exists to prove: a
  damage tick with the inventory open near a swap (`PVP-EDGE`), a flow that
  ended with its inventory screen still open (`INVENTORY_LEFT_OPEN` - and
  the automatic close that follows), every input-lock engage/release with
  its safety-valve firings, every screen open/close transition, every
  server chat line, every QoL intervention, every AimHelper and config
  change, and every command invocation. `/armorrepair log` prints the path.
- **manual-mode profiling** (the "sorta machine learning", config
  `manualProfile`, default ON, `/armorrepair profile on|off|reset`): in
  MANUAL mode the flow now watches HOW you repair - the delay between the
  piece being staged and your repair-key press (or your typed command),
  one exact sample per repair. When the option is ON, the NEXT manual
  repair replays that learned press automatically: the same command after
  the learned delay (the median of the last 8 samples, clamped to 0.5-8 s,
  with a second send after the gap to catch the ghost-item race, exactly
  like semi mode) - manual mode becomes slight-auto tuned to YOUR rhythm.
  Learning NEVER stops: with the option OFF nothing is replayed but every
  manual repair is still recorded, so switching on later starts from data
  it already has. The profile (samples, sources, replay success rate) is
  persisted in `config/armorrepair-profile.cfg` and survives restarts and
  `/armorrepair reload`; `/armorrepair profile` shows the learned delay,
  the last samples and the replay success rate; `reset` forgets all of it.
- **the recovery sweep** (the intense-PvP edge cases): when a flow ends
  without the piece back on the body (the server dropped the wear-back
  clicks mid-fight, a death reset the flow, a rollback could not proceed),
  the piece is ENQUEUED for recovery - whenever the brain is idle, the
  container is clickable and the piece still verifiably sits in its
  staging slot with its armor slot empty, the same verified number-key
  swap re-equips it (bounded re-clicks, one piece at a time, never while
  another flow runs, a single "recovering: ..." warning per piece). This
  is the self-healing answer to "sometimes multiple armor pieces are
  unequipped during intense PvP": a wear-back that did not land no longer
  strands a piece in the hotbar until the player notices. Hold-only
  endings (the v4.2.2 hold contract and the test hold) never trigger the
  sweep - a piece the flow deliberately left in your hand stays there.

### Fixed

- **a flow-left inventory screen can no longer survive any ending**: every
  terminal path (success, failure, rollback, reset, emergency abort, the
  exe-flow results) now ends with an inventory-closed guarantee, and a
  watchdog closes (and logs) a flow-owned screen that is still open a
  second after the flow ended - the "inventory is left open for longer"
  report is dead on both the packet and the exe path.
- **the rollback infinite loop**: a rollback whose restore could not
  proceed (the armor slot filled with a foreign stack mid-rollback) used
  to re-enter the rollback forever; the loop now ends and the staged piece
  is handed to the recovery sweep, which re-verifies everything against
  the live inventory before it clicks anything.
- the recovery sweep and the repair clicks share the flow input lock (the
  sweep's swap phases lock your input exactly like a grab phase), and the
  lock's engage/release events and 15 s safety-valve firings are logged.

## [4.4.6]

### Fixed

- **Your input can no longer fight the repair flow** (the live report:
  "sometimes the inventory is left open for longer, AND sometimes the armor
  is not equipped properly"). Root cause: in packet mode the flow opened a
  VANILLA inventory screen and your own input landed on the same screen
  mid-swap - a digit key swapped a random slot (`GuiContainer.
  checkHotbarKeys`), Q dropped the hovered item, E/Esc closed the screen
  (the flow re-opened it - the "stays open longer" reopen loop), and a
  click picked up items mid-verification (the verification saw a state it
  never produced and aborted, or wore the piece back wrong).
  The new **flow input lock** (config `lockInputDuringFlow`, default ON)
  blocks your keyboard and mouse for the few seconds a grab phase runs, in
  three layers - each verified against the shipped Forge 1.8.9 bytecode:
  every inventory screen opened during a phase (the flow's OR yours) becomes
  a fully-locked twin (all keys dead, all clicks dead, ONLY Esc bails);
  in-game mouse events are canceled (Forge skips the WHOLE vanilla mouse
  processing for a canceled event - attack/use/pick never fire); and all
  keys are force-unpressed every tick, which beats every polled consumer
  (movement, the Q drop - the world tick reads them before the next input
  loop). The send/watch phases (no screen) never lock - you play, fight and
  aim through them; the exe mode keeps its own announced-key guard; a hard
  valve releases the input after 15 s no matter what; and the lock never
  carries across a world change. The AimHelper stands down while the lock
  holds (a rotating camera and a moving-armor flow would fight).

## [4.4.5]

### Changed

- **faster armor repair**: the swap confirms (unequip and wear-back) are
  polled every tick instead of waiting out fixed delays - the flow moves on
  the moment the synced inventory shows the step landed, with the same
  total patience for server sync lag as before. The 0.75 s gap between the
  two repair sends (semi/full) is polled too: when the first send already
  repaired the piece, the wear-back starts right away instead of after the
  gap.
- **the repair key re-arms faster after a confirmed repair**: a verified
  re-equip re-arms the key after 0.5 s instead of the full 1 s cooldown
  (the same rule the bottle drop uses) - the whole set repairs one piece
  after another. Failures, timeouts and restorations that did not land
  keep the full cooldown.

## [4.4.4]

### Changed

- **ONE op clears the WHOLE hotbar of bottles**: the drop op no longer
  handles a single slot - it chains through every hotbar slot that still
  holds the verified bottle id (select, drop, next slot), restoring your
  held item once at the end. The packet path drops slot after slot inside
  one S_BOTTLE op; the exe path does the same with real key presses. A
  fight that left bottles in 4 slots now clears in a couple of seconds
  instead of one calm window per slot.
- **the exe-mode whole-stack drop is one real Ctrl+Q chord per stack**
  (new helper protocol command `MCHORD`, helper 4.2.0): the modifier is
  held down past the key's release so the client tick that drains the
  press reads it as held - the whole stack drops in ONE press instead of
  one verified tap per item. A helper exe older than 4.2.0 answers
  ERR UNKNOWN, the mod memoizes that and falls back to the per-item taps
  (every existing helper version keeps working). The bundled
  ArmorRepairHelper.exe is rebuilt at 4.2.0.

## [4.4.3]

### Changed

- **the empty-bottle drop is much faster** (config `dropWholeStack`, default
  on): the WHOLE empty-bottle stack drops in one op instead of one item -
  the packet path sends the vanilla C07 DROP_ALL_ITEMS packet (the exact
  Ctrl+Q code path, one packet, server-correct), the exe path taps the drop
  key once per item with a verified count check after every tap (no
  modifier chord, works with every helper exe version).
- **every bottle slot clears within the same calm window**: a successful
  drop re-arms after a short 0.5 s gap instead of the full cooldown - the
  leftover bottles from a fight are gone within seconds, not one per
  cooldown window. A FAILED drop keeps the long quiet-down.

## [4.4.2]

### Changed

- **the repair flow NEVER moves an existing hotbar item** (the 4.4.2
  no-displacement rule): the repair slot (default hotbar slot 3) is used
  while it is EMPTY; when it holds an item - your sword, a potion, blocks -
  the LAST FREE hotbar slot stages instead and the item stays exactly where
  it is, before and after the repair. With a completely full hotbar the
  request is refused with a clean chat line BEFORE anything is clicked
  (`/armorrepair slot N` picks another repair slot). The v4.3.0 relocation
  dance and the v4.3.1 direct occupied-swap displacement (vanilla's
  getFirstEmptyStack jump - the "my item moved" bug) are removed.
- **faster with an occupied repair slot**: the relocation cycles are gone -
  an occupied repair slot now costs exactly the same two inventory opens
  (unequip + wear-back) as a free one, instead of two extra open/close
  round-trips per relocation.

## [4.4.1]

### Fixed

- **the AimHelper no longer aims behind an open menu**: while your
  inventory, a chest or any other container screen is open (chat and the
  AimHelper GUI included) the assist does nothing - the camera used to
  keep rotating invisibly behind the GUI. Vanilla gates its own keybinds
  the same way.
- **semi/full reliability** (exe mode): every repair-command send is now
  verified - when the posted macro key press never lands (some OptiFine/
  5zig-style keybind patches eat it), the command goes out through the
  identical chat-Enter packet directly instead of silently never sending
  and ending UNREPAIRED. The macro key is read from the live keybinding
  (a rebind without a config reload works) and a mouse-bound macro key
  sends the same way instead of stalling the flow into a dead watch.

## [4.4.0]

### Added

- **Three repair modes** (`/armorrepair mode`, config `mode`):
  - **manual** (default) - the repair key stages + holds the most damaged
    piece; YOU repair it with the macro key and the piece goes back on when
    the damage drops. No command is ever sent by the flow.
  - **semi** - the key stages + holds the piece, then the flow sends the
    repair command TWICE itself (the exact chat-Enter packet; in exe mode
    as two real macro-key presses) and wears the piece back when the repair
    lands. When the first send already repaired the piece, the second one
    is skipped.
  - **full** - like semi, and the flow also starts itself when armor falls
    under `autoRepairBelow` percent (full mode only - manual and semi never
    trigger themselves).
- **The AimHelper** - the aim-assist feature is now built into the mod (one
  jar instead of two): toggle key G, settings GUI key H, and a player
  ignore list - `/aimhelper add|remove <player-name>` - so the assist never
  targets that player. Every setting, the enabled state and the ignore
  list are persisted to the config (category `aimhelper`); the GUI's Apply
  button saves too.
- **Input QoL guards** (each switchable, `/armorrepair qol`):
  - the chat opens on the SECOND T press inside a short window - a single
    accidental press opens nothing (the slash key and command links are
    untouched);
  - chests, trapped chests and ender chests open on the SECOND right-click
    - an accidental right-click never exposes the chest (sneak-clicks and
    held-button repeats keep their vanilla behaviour);
  - the cinematic (smooth) camera is forced back off the moment anything
    turns it on.

### Changed

- The wear-back watch is always part of the flow now (the old
  `autoWearBack=false` hold-only option is gone - all three modes end with
  the piece back on your body). `autoRepairBelow` only applies in full
  mode. `wearBackOnTimeout` and the verified restoration are unchanged.

## [4.3.1]

### Fixed

- **Restoration is now verified, never assumed**: after the wear-back swap
  the flow checks BOTH sides through the synced view - the repaired piece at
  its destination (armor slot) AND the repair slot no longer holding it -
  after a short verify delay, with bounded re-clicks while the view still
  shows the original state. Only a confirmed restoration reports success. A
  failed one reports a FAILURE that names the slot the piece still sits in
  (the item is never silently lost track of), and the automatic trigger
  backs off like after any other unconfirmed flow.
- **The exe flow's result is double-checked**: a wear-back that the helper
  reports as done is re-verified against a fresh snapshot before any "back
  on your body" line is echoed; a claim that did not land becomes a failure
  line.

### Changed

- **No more "no empty hotbar slot" refusal**: with the repair slot occupied
  and no free hotbar slot, the piece is swapped DIRECTLY with the occupier
  through the same number-key swap (vanilla 1.8.9 relocates the occupier to
  the first free inventory slot, or pure-swaps same-type armor; a fully
  full inventory makes the click a clean no-op that the verification
  catches and reports). You manage your inventory space; the outcome line
  names where your item went. The deterministic relocate-and-return is
  still preferred when an empty hotbar slot exists.
- **Chat noise cut to two lines per cycle**: the pre-swap hint (now also
  carrying the "repair it there, it goes back on automatically" prompt) and
  the outcome line - which now also names the displaced item's new slot.
  The bottle-drop success, the exe fallback note, the "you re-equipped it
  yourself" outcome and the auto-trigger bookkeeping moved to the
  console/log; `/armorrepair test` verdicts and safety instructions stay in
  the chat.

### Tests

- The headless suite grew to 342 checks: the occupied-staging swap (packet
  and exe), the full-inventory vanilla no-op, the failed restoration (the
  server rejects the wear-back - never a success line, bounded retries) and
  the exe-side truth check (a stale worn claim becomes a failure line). The
  packet simulator now models vanilla mode-2 exactly (armor slots are
  InventoryPlayer-backed; same-type armor pure-swaps; no free slot = no-op).

## [4.3.0]

### Added

- **Automatic wear-back**: after the piece is held, the mod watches its
  synced durability; the moment your repair lands (macro key or chat - the
  mod still never sends the command itself), the piece is swapped back onto
  your body and the held item is restored. When nothing happens within
  `repairWaitTicks` (10 s), the piece is re-equipped **UNREPAIRED** with a
  clear warning (`wearBackOnTimeout`, default on) - you never fight without
  armor because a repair did not happen, and no message ever claims a
  repair that did not occur. Set `autoWearBack: false` for the 4.2.2
  hold-only behaviour.
- **Configurable repair slot** (`repairSlot`, default **3**): the piece is
  swapped into that hotbar slot instead of "the first empty one". When the
  slot holds an item, it first moves to the last empty hotbar slot (a pure
  two-way hotbar swap, announced in chat) and returns right after the
  re-equip - your sword and potions never get shuffled by the vanilla
  first-free-slot jump, and they come back to their own slots.
- **Automatic trigger** (`autoRepairBelow`, default **30**): the flow starts
  itself when the most damaged worn piece falls under that remaining
  durability percent, with a chat hint BEFORE anything is swapped. After a
  run without a confirmed repair the trigger backs off for `autoRetryTicks`
  (30 s) so a fight never turns into a swap/hold/timeout loop. `0` = off.
- **Empty-bottle drop** (`dropEmptyBottles`, default on): when you are calm
  (no attacks, item uses or damage for 2 s), the mod holds one empty glass
  bottle from the hotbar, presses Q once and restores your held item - the
  leftover of a drunk potion, gone without opening the inventory. Potions
  are never dropped (a water bottle is a potion item, not a bottle).
- Chat hints before every automated action: what will move where, the
  repair-landed / no-repair-detected outcomes, and where the repair slot's
  item went and came back.

### Changed

- the headless end-to-end suite grew from 212 to 297 checks: the full
  automated cycle in both input modes (relocate -> swap -> hold -> repair
  -> wear-back -> layout restored), the timeout and player-intervened
  watch outcomes, the trigger/backoff gating and the bottle-drop gates.

## [4.2.2]

THE v4.2.1 live report, in one line: the flow did EVERYTHING - and the piece
was never repaired, while the same command typed by the PLAYER holding the
piece always worked. The fix that cannot race: **send nothing**.

### Changed

- **HOLD-ONLY FLOW - the mod puts the piece in your hand and stops.** The
  repair keybind (default Y, twice - double-press safety unchanged) now
  does exactly TWO things: it swaps the most damaged worn piece into an
  EMPTY hotbar slot (the build-19 rule, re-checked at press time) and
  selects that slot - the piece is HELD in your hand. THAT IS ALL. No
  repair command is sent (the 4.2.1 ghost-item failure: the command never
  repaired the mod-held piece - a desync between the swap / held-change /
  command inside one tick batch), nothing is swapped back and no splash
  healing potion is selected. YOU repair the piece yourself - one press of
  the macro key (default TAB) or plain chat, exactly the command that
  always worked when YOU held the piece - and re-equip it by hand when you
  are done. Everything that made the flow safe is unchanged: the verified
  hover before every key press, the guarded screens, the cursor restore,
  the pre-hold rollback (a filled staging slot, a refused swap, helper
  death and a dead player still roll back exactly as before).
- `/armorrepair test`: the PASS verdict is the hold itself (there is no
  reply chain left to prove); a FAIL still rolls the armor back.

### Removed

- the automatic repair command stage, the server-reply matching
  (`successPattern` / `failurePatterns` / `repairTimeoutTicks` are unused
  and kept for config compatibility), the swap-back and the potion select
  (`preferHealPotion` unused as well) - in BOTH input modes: the exe flow
  ends at the hold digit and the packet-mode brain ends at the held-slot
  selection. The macro keybind (TAB) is unchanged and is now purely the
  player's own manual repair key; the helper exe is untouched (4.1.1,
  byte-identical, protocol unchanged).

## [4.2.1] - 2026-12-03 (builds 1.8.9-18/19)

THE live 4.2.0-17 intensive run (15 repair attempts on real Windows): the
coordinate pipeline itself PASSED everywhere (`/armorrepair diagnose` PASS
5/5, every in-flow hover verify PASS, helper DPI `pA=1 hA=1 wA=1
matched=1`) - two OTHER layers failed, and both are fixed here.

### Fixed

- **The macro key press never sent the command (15/15 flows died with
  "no send recorded")**. Every other exe input worked on that machine:
  the E/digit presses consumed by an open GUI landed, the no-screen
  armor-held select landed, all hovers verified - only the macro TAB
  press, which needs the no-screen runTick keybind tick
  (`KeyBinding.onTick`), was eaten between `PostMessageW` and the keybind
  (OptiFine/5zig/ModernKeyBinding patch exactly that surface). The flow
  now falls back ONCE to a direct client-thread send of the same
  chat-Enter mirror (`GamePort.directSendCommand`): the identical C01
  packet the tick drain builds, re-checked against the marker first, with
  the drain-vs-fallback double-send race closed from both sides
  (already-ticked presses drained; a bounded 600 ms suppression window
  consumes late straggler presses; a stale window is dropped when the
  next flow's macro step starts). A send that was already recorded in the
  window with a DIFFERENT command (config reload) is still never
  confirmed and never fallback-ed - the exact-string contract is intact.
  The abort message now names the exact stage (`macro diagnostics: N
  keybind press(es) seen, M swallowed by an open screen (last by
  "ScreenName")`) instead of a bare "no send recorded".
- **False `ERR MOVE` hover refusals killed whole flows** (~5% of moves;
  two live CATASTROPHICs were rollbacks hitting a refusal):
  `SendInput` only queues the injected absolute move - the immediate
  `GetCursorPos` readback sampled the cursor at its pre-move position
  ("ERR MOVE 936 457 960 591" with 960,591 exactly where it was parked,
  or the tails 1293,507 / 962,594 where the player's own hand had just
  moved it). Helper 4.1.1 polls a bounded ~60 ms settle window before
  refusing (the arrival requirement itself unchanged), and the flow
  re-aims and retries a refused hover instead of dying on the first one
  (a refusal never kills a rollback anymore).

### Added

- Headless scenarios 7b/7c/7d: the live 4.2.0-17 regressions pinned -
  the silent keybind recovered by the fallback (and a straggler keybind
  tick afterwards must NOT double-send the C01), the fallback refused
  (clean abort with the stage diagnostics, nothing sent), and transient
  `ERR MOVE` refusals retried to a full success.

## [4.2.0] - 2026-12-02 (builds 1.8.9-13..17)

This release line shipped the macro-key command send TOGETHER with the
hover-failure root-cause fix below (the same content carried an older
"[4.3.0] - unreleased" heading that was never published as its own version).


The repair command is sent with ONE real key press. The whole
chat-typing chain (chat key, WM_CHAR run, field read-back, Enter) is
gone - and with it the entire WM_CHAR surface the 2026-12 audit pinned.

### Added

- **The repair macro keybind** (`key.armorrepair.repairmacro`, default TAB,
  rebindable under Options > Controls > Armor Repair): a real press - the
  player's own, or the one the helper exe posts mid-flow - sends the
  configured command (`command`, default `/repair hand`) exactly like a
  chat Enter would. The send is a bytecode-verified mirror of Forge 1.8.9
  `GuiScreen.sendChatMessage(msg, true)` (`addToSentMessages` ->
  `ClientCommandHandler` gate -> `EntityPlayerSP.sendChatMessage`; the
  gate returns 0 silently for server-side commands, so `/repair hand`
  falls through to the same `C01PacketChatMessage` a typed line builds).
  Vanilla gating stays exact: Minecraft only ticks keybinds while no
  screen is open, so a press while any screen is up is swallowed, never
  queued - the send can only happen in-game. One press = one send.
- `MacroSend`: the send marker the exe flow verifies against - an exact
  string plus a timestamp floor, the typed-field read-back's replacement
  one level up (a press that never sends, or a command that changed under
  the flow, aborts the flow unconfirmed with nothing verified).

### Changed

- **The exe flow sends the command with one macro key press** (was: chat
  key + WM_CHAR run + exact field read-back + Enter + waitFor chat
  closed). No chat screen is ever opened, no text field exists, no WM_CHAR
  is typed; one key press is one merged key event whose synthesized
  character the keycode branch never reads. The exe protocol keeps
  `MCHAR`/`MENTER` and the WinPump model keeps pinning the
  TranslateMessage/retained-merge verdict - but the flow no longer routes
  through it.
- Removed with the typing step: `GamePort.chatFieldText`/`chatKeyVk` (and
  the `GuiChat.inputField` reflection), `HelperLink.type`/`pressEnter`,
  `GuardedScreens.GuardedChat`, `InputGuard.expectText`/`consumeChar`, and
  the handler's chat-screen swap in `onGuiOpen`. The inventory guard
  (click-dead, announced digits only) is unchanged.
- The headless end-to-end suite grows to **246 checks** (was 228): the
  macro keybind is pinned end to end - one merged TAB event per flow, zero
  standalone keycode-0 events (the flow types nothing), zero open-chat
  events, per-press drain semantics, the vanilla swallow-while-screen-open
  gating, plus two new failure scenarios: a macro press that never sends
  (caught with NOTHING reaching the server) and a mid-flow command change
  (never confirmed; the flow aborts unconfirmed and rolls back).

### Fixed

- **The live "WINRECT: ERR RECT -1091305472 <y> 1920 1137" repair failures**
  (4.2.0-13, and the same signature as the misattributed 4.1.0 run): the
  helper's `readWindowRect` handed an **uninitialized `POINT`** to
  `ClientToScreen` - a Win32 call that *transforms the point it is given*,
  it does not write the client origin into it. Every geometry read
  therefore converted stack garbage into the window's client origin
  (garbage X constant per call site, Y drifting per attempt) next to a
  perfectly valid client size from `GetClientRect` (1920x1137). Nothing
  was ever moved or mis-clicked: `rectSane` in the helper and
  `rectPlausible` in the mod refused every such read, the flow aborted
  before the swap, and the corrupted numbers went to the log verbatim -
  the safety net did exactly what it was built for, while the source of
  the garbage sat one line above it. The `POINT` is now initialized with
  the client rect's top-left (always (0,0)) before the conversion; the
  rebuilt exe ships in both `native/` and the jar resources.
- **The protocol regression test now exercises the real geometry path.**
  The mock build used to hardcode the `winRect` stub (100 50 854 480 0),
  so every Linux test passed while the real `readWindowRect` was broken on
  Windows. `rectSane`/`readWindowRect`/`winRect` moved to the shared
  section and the mock supplies a geometry layer (an 854x480 client rect
  mapping to screen (100,50) - the same numbers the stub returned). The
  mock `ClientToScreen` fails the test if it is handed anything but the
  freshly-read client origin: `GetClientRect` always reports left/top
  (0,0), so any other `pt` content reaching a Win32 call is stack garbage.

### Fixed

- **The armor-slot aim missed by exactly 60 GUI px whenever a potion
  effect was active** (the live 4.2.0-14 "no slot as hovered" failure,
  months old): vanilla 1.8.9 `GuiInventory` extends
  `InventoryEffectRenderer`, whose `initGui` re-anchors the whole
  container to `160 + (width - xSize - 200) / 2` while ANY potion effect
  is active (the effect list is drawn at `guiLeft - 124`). The aim used to
  re-derive `(width - 176) / 2`, so with Strength II running the cursor
  landed on the vanilla "Strength II" potion panel, 120 real px left of
  the helmet slot at GUI scale 2 - confirmed by pixel-measuring the live
  screenshot (helmet center measured (938,433), aim computed (816,434)).
  The aim now reads `GuiContainer.guiLeft/guiTop` from the LIVE screen
  instance (correct for effects, creative, resizes and any other layout by
  construction). The shift is proportional to GUI scale, which is why
  changing the scale never fixed it. The verified-hover safety chain
  worked exactly as designed all along - it refused to press while the
  target was wrong; nothing was ever moved by this bug.
- The helper helper-version string is now meaningful at runtime (4.1.0;
  4.0.0 kept reporting the same string across several native fixes).

### Added

- **`/armorrepair diagnose`** - the cursor-only diagnostic: opens the
  inventory with a real key press, aims the REAL Windows cursor at the
  helmet slot through the repair flow's exact pipeline and reports every
  coordinate layer in the log under `[AR-DIAG]` - and NEVER presses a
  digit, swaps an item, sends a command or changes the selection. A PASS
  explicitly means "Minecraft recognizes container slot 5 as hovered"; a
  FAIL names the layer that disagreed (Windows moved the cursor elsewhere
  / the target maps to no slot / LWJGL sees the right point but the game
  names another slot).
- **`[AR-DIAG]` coordinate tracing** for every hover attempt of a repair
  flow: computed target, helper cursor readback (actual + physical), the
  full Minecraft-side snapshot (mc version, screen class, window id,
  requested slot, expected item, GUI scale, GuiScreen dims,
  ScaledResolution dims, LWJGL display dims, LWJGL mouse, LIVE
  guiLeft/guiTop, slot center) and the verify verdict with settling time.
  INFO during `/armorrepair test` and for every verify failure; debug
  otherwise - normal gameplay stays clean.
- **Helper protocol 4.1.0** (Java parser + tests updated together):
  `HELLO` carries the DPI diagnostic `pA/hA/wA/matched`, `WINRECT`
  appends the virtual-desktop metrics, `MHOVER` returns the post-move
  cursor readback or `ERR MOVE` with both points.
- Native regression tests for the DPI decision (`DIAGDPI`: all three
  awareness values, window-context precedence, unknown-parent fallback,
  setter-called-but-readback-differs must never report a match), the
  SendInput normalization math (`DIAGNORM`: corners, center, negative
  virtual-desktop origins, off-desktop refusals), invalid window
  geometry, the 1 px rounding slack and the cursor-miss refusal; headless
  regression #17 pins the diagnose flow's safety contract (297 checks).

### Changed

- **Helper DPI-awareness handling rewritten** (4.0.0 treated system and
  per-monitor awareness identically and claimed a match just because a
  setter was called): the target is the MC window's EFFECTIVE awareness
  (Win10 window query) else the parent process value; the request uses
  the API that can express it (`SetProcessDpiAwareness(2)` via shcore for
  per-monitor); the result is verified by READBACK and reported in HELLO;
  when the window's context differs from the helper's process default,
  every coordinate operation runs scoped in the window's context and
  restores it immediately. All APIs are resolved dynamically (usable back
  to Win7); unverifiable setups are reported, never claimed as matched.

## [4.1.0] - unreleased

The mod becomes a pure coordinator, the exe does everything, and the whole
flow is now verified end to end by a headless live test.

### Added

- **Double-press safety** (`requireDoublePress`, default on, runtime command
  `/armorrepair safety [on|off]`): the repair key must be pressed TWICE
  within half a second before a flow starts - a single accidental press
  mid-fight does nothing but draw one gray hint line ("Press Y again to
  repair"). The default repair key moves from R to **Y**.
- **Headless end-to-end test** (`headless/`, 228 checks in 16 scenarios, runs in
  CI on every push): the flow engine was split behind two seams (`GamePort` for
  every state read, `HelperLink` for every exe command), making `NativeFlow`
  itself Minecraft-free - so the test drives the REAL engine, the exact
  class that ships in the jar, against a TWO-LAYER simulator of everything
  between the exe's `PostMessageW` calls and the vanilla client's actions:
  `WinPump` models the OS/LWJGL input layer at source level (thread message
  queue, the native `PeekMessage`/`TranslateMessage`/`DispatchMessage` pump,
  `WindowsKeyboard`'s retained-event merge and per-VK dedup - verified
  against the exact lwjgl-platform 2.9.4-nightly-20150209 binaries MC 1.8.9
  ships), and `SimGame` models the vanilla 1.8.9 mechanics transcribed from
  the decompiled sources (runTick key handling, the GuiContainer
  close/hotbar-swap paths, `Container.slotClick` mode 2 including the
  `getFirstEmptyStack` relocation, GuiChat typing, the `isPointInRegion`
  hover math). Scenarios:
  both happy paths, permission/refusal/timeout rollbacks, the 3.0.0
  hover-drift bug as a permanent regression (wrong coordinates now PROVEN to
  mean a hard abort with nothing pressed), corrupted typing caught by the
  read-back, a mid-flow helper death recovered through the exe, the
  dead-player catastrophic path, the brain's gating, and three audit
  regressions: a staging slot that fills mid-flow (pickup), an armor slot
  that fills again before the restore, and a success-looking chat line
  that arrives before the command was sent. Two pump scenarios pin the
  source-level PostMessageW/TranslateMessage/WM_CHAR verdict from the
  external review: the merged T/Enter events (the chat-opening T and the
  sending Enter each arrive as ONE combined event - no stray 't', one
  command), WM_CHAR-only typing (no character can ever be duplicated),
  the auto-repeat per-VK dedup, and the REJECTED keyed-char typing design
  (WM_KEYDOWN + WM_CHAR per character), which the model shows doubles
  every character and which the exact field read-back must abort with
  nothing reaching the server. Every scenario
  asserts the click-safety invariant: no digit is ever pressed while any
  slot other than the target armor slot is hovered, and nothing outside the
  armor slot and the staging slot ever moves.

### Changed

- **The exe now opens and closes every screen with real key presses** - the
  mod never calls `displayGuiScreen`/`closeScreen` for a flow anymore. The
  helper presses the player's real inventory key (the vanilla `runTick` E
  path sends C16 and opens the screen; pressing it again closes through the
  vanilla `GuiContainer.keyTyped` path, C0D) and the real chat key (the
  vanilla T path). The click/key guard survives through `GuiOpenEvent`:
  while a flow is active the freshly opened vanilla screen is swapped for
  its guarded twin, so the player's clicks stay dead mid-flow (Esc and the
  inventory key always work).
- The helper exe unpacks to the mod's config folder
  (`<gameDir>/config/armorrepair/ArmorRepairHelper.exe`, with a README.txt)
  instead of a temp directory - visible to users, survives disk cleanup,
  refreshed from the jar whenever the bundled bytes change.

### Fixed

- `McPort` initially read the armor slots with an inverted index convention
  (helmet verified against the boots slot) - caught by the new headless
  test before it ever shipped.
- **Engineering audit (2026-12)**, every fix regression-tested:
  - the heartbeat PING and a running flow shared the helper pipe without
    synchronization - a PING landing mid-flow could consume the flow's
    response (or vice versa) and fail a healthy flow; every
    command+response pair is now serialized under a protocol lock;
  - the "armor only ever swaps with an EMPTY staging slot" invariant was
    checked only at planning time - a pickup between planning and the
    digit press made vanilla relocate the displaced item (the sword jump,
    resurrected by timing). Both sides of the exchange are now re-verified
    at press time (exe mode) / click time (packet mode), aborting with
    nothing pressed and nothing displaced;
  - a success-looking chat line that arrived before the command was sent
    could confirm a repair the server never performed; the reply queue is
    cleared right before Enter;
  - a mid-flow helper death could hit the 3 s restart throttle and demand
    manual action although a retry 3 s later would succeed; the flow now
    waits out the throttle and retries once;
  - the stale protocol-v3 copy of the helper source (`src/main/c/`) is
    removed - `native/ArmorRepairHelper.c` is the single authoritative
    source (CI, docs and the build already used only that one);
  - documentation: the LWJGL keycode-mapping mechanism is corrected in the
    helper source header, WinKeys, HELPER_PROTOCOL.md and this log's
    engineering facts (the keycode comes from the virtual key, not the
    lParam scancode - verified against the shipped LWJGL 2.9.4 sources);
    the release notes template said the default key was R.
  - **first live Windows run (build 8)**: the helper's WINRECT read a
    window client origin of ~-1141505040 (stale/recycled-window
    coordinates drifting per query) while the same HWND still delivered
    keys, so the flow aimed the cursor at MHOVER -1141504368 910 and the
    helper's SendInput bounds refusal aborted the flow - nothing was
    moved. The rect path is now validated end to end: the helper bounds
    the read against the virtual desktop, re-discovers the window once on
    an implausible rect and answers `ERR RECT <values>`; the mod rejects
    an implausible reply and refuses a hover target outside its own
    client rect, logging the full geometry. Regression: the live
    signature is replayed in the headless suite (228 checks).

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
