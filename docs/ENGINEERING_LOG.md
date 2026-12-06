# Engineering log - hard-won facts

Everything in this file was learned by debugging real behavior (much of it
live on the SkyPVP server). It is the reason the code looks the way it
does. When touching related code, read the matching section first.

## Minecraft 1.8.9 container/slot facts

Vanilla player container (`ContainerPlayer`, window 0) slot numbering:

```
 0      crafting result   (x 144, y 36)
 1-4    2x2 craft grid    (88/106 + 18j, 26 + 18i)
 5-8    armor             (x 8; y = 8 + 18k; 5 = helmet .. 8 = boots)
 9-35   main inventory    (8 + 18j, 84 + 18l) - 3 rows of 9
 36-44  hotbar            (8 + 18i, 142) - 36 = hotbar slot 0
```

`GuiInventory` is a 176x166 GUI; `GuiContainer.initGui` computes
`guiLeft = (width - xSize) / 2`, `guiTop = (height - ySize) / 2`. Slot hit
regions are 18x18 (`isPointInRegion` allows x/y in `[pos-1, pos+17]`).

- **Mode-2 (number-key) swaps swap THE HOVERED SLOT** with the hotbar slot
  given as the button - `GuiContainer.checkHotbarKeys` calls
  `handleMouseClick(theSlot, theSlot.slotNumber, i, 2)`. It only fires when
  nothing is held on the cursor (`inventory.getItemStack() == null`) and a
  slot is hovered (`theSlot != null`).
- **Mode-2 swaps with a NON-empty hotbar slot relocate items**: vanilla
  moves the displaced item via `InventoryPlayer.getFirstEmptyStack`, which
  scans the hotbar first. This is the v1.x "my sword jumped to another
  slot" bug. Armor <-> EMPTY hotbar slot is a pure two-way exchange.
- **Mode-2 (slotClick) exact semantics, verified line by line in the
  decompiled `Container.slotClick`**: the clicked stack is COPIED to the
  hotbar slot first; only when the displaced hotbar item cannot enter the
  clicked slot (e.g. a sword into an armor slot) is it relocated through
  `getFirstEmptyStack` (which scans `mainInventory` 0-35 = hotbar 0-8 FIRST,
  then the main rows) - and the swap is refused outright when no empty
  slot exists. `SimGame.swapMode2` in `headless/` is a transcription of
  that code and must stay in sync with it.
- `keyTyped` in `GuiContainer` handles ESC/inventory-key close itself, then
  calls `checkHotbarKeys(keyCode)`, then the drop/pick-block keys (Q over a
  hovered slot drops it!). Overriding `keyTyped` does NOT block
  `checkHotbarKeys` - that is why the input guard must gate keys, not just
  swallow them (see ARCHITECTURE.md).
- Hotbar digit keys work in TWO places: inside a `GuiContainer` they SWAP
  the hovered slot (`checkHotbarKeys`), with no screen they SELECT the
  hotbar slot (`Minecraft.runTick` keybind processing, sends C09). The
  flow closes the inventory before the select-digit for exactly this
  reason.
- `EntityPlayerSP.closeScreen()` sends `C0DPacketCloseWindow(windowId)`,
  clears the cursor stack and closes the screen - the exact vanilla
  ESC/inventory-key path. The E-key open path is
  `C16PacketClientStatus(OPEN_INVENTORY_ACHIEVEMENT)` +
  `displayGuiScreen(new GuiInventory)` - bit-identical when the mod issues
  the same two calls (verified in the decompiled `runTick`).
- **The runTick keybind loops are gated on `currentScreen == null`**
  (verified): with a screen open, E goes to `GuiContainer.keyTyped` (close),
  digits go to `checkHotbarKeys` (swap the hovered slot). That is why the
  exe presses E once with no screen open (open) and once with the screen
  open (close) - the SAME key, two different vanilla paths, exactly like a
  player.
- **`GuiOpenEvent` (Forge 1.8.9)** fires from `displayGuiScreen` with a
  PUBLIC `gui` field - assigning a replacement instance swaps the screen
  that opens. This is how the guarded twins survive the exe-opened screens:
  the vanilla client opens the real screen for a real key press, the event
  handler swaps in `GuardedInventory`/`GuardedChat` while a flow is active.
- `GuiChat.inputField` is protected (SRG `field_146415_a`) - readable from
  a subclass (the guarded chat) and reflectively (both names) otherwise.
- **TWO armor-index conventions exist in this codebase and they are
  OPPOSITE**: `RepairBrain.Snapshot.armor[]` is BOOTS-first
  (`armor[0]=boots .. armor[3]=helmet`, read as container slot `8-i`), while
  `NativeFlow`/`GamePort.armorView` is HELMET-first (`armorIndex 0..3` =
  container slot `5+armorIndex`). The initial McPort read the armor slots
  with the inverted formula (helmet verified against the boots slot) - the
  headless test caught it before it ever shipped. Keep the mapping comments
  at both boundaries and never "simplify" them apart.
- Forge 1.8.9 has **no outgoing chat event** (only
  `ClientChatReceivedEvent`; `ClientChatEvent` came much later). To make
  sure the typed command cannot be corrupted, the flow READS BACK the chat
  input field before pressing Enter instead of hooking the send path.

## LWJGL 2.9.4 input internals (verified against the shipped sources)

- Posted `WM_KEYDOWN`/`WM_KEYUP`/`WM_CHAR` messages DO arrive as normal
  Keyboard events: the native `lwjglWindowProc` forwards every message to
  `WindowsDisplay.doHandleMessage`, which routes `WM_KEYDOWN`/`WM_KEYUP`
  through `WindowsKeyboard.handleKey` and `WM_CHAR` through
  `WindowsKeyboard.handleChar`.
- **The LWJGL keycode comes from the VIRTUAL KEY (wParam), not the
  scancode**: `handleKey` calls `WindowsKeycodes.mapVirtualKeyToLWJGLCode(virt_key)`,
  a pure VK->KEY switch (verified in the shipped WindowsKeycodes source).
  The lParam scancode is used ONLY by `translateExtended` to disambiguate
  L/R shift (scan 0x36) and the extended flag for L/R ctrl/alt - and the
  helper derives correct scancodes anyway (`MapVirtualKeyW(vk,
  MAPVK_VK_TO_VSC_EX)`), so the posted key matches physical input on both
  levels. (An earlier version of this log claimed the keycode was
  scancode-derived and that a zero scancode would arrive as keycode 0 -
  wrong, corrected after reading the actual WindowsKeyboard source.)
- **LWJGL filters duplicate down/up events per VK**
  (`virt_key_down_buffer`): a WM_KEYDOWN whose VK is already marked down
  is dropped, and vice versa. The helper always posts a balanced
  down+up pair with the proper bit30/bit31 state bits, so nothing is
  filtered away.
- **The native pump, source-verified**: `Java_org_lwjgl_opengl_WindowsDisplay_nUpdate`
  calls `handleMessages`, whose loop is
  `while (PeekMessage(&msg, NULL, 0, 0, PM_REMOVE)) { TranslateMessage(&msg); DispatchMessage(&msg); }`
  - no window filter and no message-range filter, so every posted
  message runs through TranslateMessage. `PeekMessageW`,
  `TranslateMessage` and `DispatchMessageW` are all in the import table
  of the exact `lwjgl64.dll` MC 1.8.9 ships (lwjgl-platform
  2.9.4-nightly-20150209, taken from the local Gradle cache and
  inspected directly) - the pump path is a property of the shipped
  binary, not a GitHub-master guess.
- `TranslateMessage` turns a WM_KEYDOWN into a WM_CHAR posted to the
  queue TAIL for keys that map to a character under the CURRENT
  keyboard state (so it is dispatched right after the key). Two
  consequences: a synthesized char would follow the player's live
  modifier/caps state, and EVERY posted WM_KEYDOWN gets a char
  synthesized - which is exactly why the helper types with WM_CHAR ONLY
  (`MCHAR`): deterministic, and no KEYDOWN left for TranslateMessage to
  double.
- **The retained-event merge** (`WindowsKeyboard.handleKey` /
  `handleChar`, verified in the shipped 2.9.4-nightly bytecode, not just
  GitHub master): `handleKey` parks each key event as "retained" with
  char 0; a WM_CHAR arriving while a char-less key event is retained
  MERGES into it; the next `handleKey` or the frame's `read()` flushes
  the combined event. A posted WM_KEYDOWN plus its synthesized WM_CHAR
  therefore reach Minecraft as ONE combined Keyboard event (keycode 28
  AND char '\r' for Enter - what GuiChat sends on), never as a separate
  char event that could type into a text field.
- **No duplicate characters are possible** (the external review's
  question, settled at source level and pinned as regressions): `MKEY`
  posts only WM_KEYDOWN/WM_KEYUP (T, E, Enter, ESC, digits) - their
  synthesized chars ride INSIDE the merged key events, where GuiChat's
  keycode branches use them for nothing; `MCHAR` posts only WM_CHAR -
  standalone keycode-0 events with nothing to double. The REJECTED
  alternative (typing each character as WM_KEYDOWN + WM_CHAR) is
  modeled in `headless/WinPump.java` (`postKeyedCharRun`) and
  demonstrably DOUBLES every character: the synthesized char types
  through GuiTextField's default case, the explicit char through
  `keyTyped(char, 0)`. The headless suite pins both the doubling itself
  and that the exact field read-back aborts it with NOTHING reaching
  the server.
- **Minecraft 1.8.9 routing** (MCP 9.19 decompile): with no screen
  open, runTick feeds every event through `KeyBinding.onTick(keycode)`
  and polls the keybinds (chat open, inventory open + C16, hotbar
  digits + C09) only AFTER the whole batch - so the T that opens the
  chat can never type its own 't' into the freshly opened field (its
  merged key event was consumed in-game, before the screen existed).
  A screen open at frame start drains the whole batch itself
  (`GuiScreen.handleInput` -> `handleKeyboardInput` ->
  `keyTyped(char, keyCode)`, DOWN events only); GuiChat sends on key
  28/156 and types every other event's char through GuiTextField's
  default case (filtered by `ChatAllowedCharacters.isAllowedCharacter`:
  char >= 32, char != 127, char != 167).
- The whole chain - thread message queue, pump, TranslateMessage,
  retained-event merge, per-VK dedup, runTick routing - is modeled 1:1
  in `headless/WinPump.java` (the OS/LWJGL layer) + `SimGame.java`
  (the vanilla routing) and exercised end to end by the headless suite:
  the two pump scenarios assert the merged T/Enter events, the
  WM_CHAR-only typing, the auto-repeat dedup and the rejected-design
  doubling.
- **Posted `WM_MOUSEMOVE` proved NOT to move the GUI cursor in the live
  3.0.0 test** (`GuiContainer.theSlot` kept reporting the slot under the
  player's REAL cursor while the posted target sat elsewhere). Whatever
  the exact filtering layer, the reliable way to move the game's mouse is
  a REAL input event: the helper's `MHOVER` uses
  `SendInput(MOUSEEVENTF_ABSOLUTE | MOUSEEVENTF_VIRTUALDESK)` and the OS
  delivers a genuine `WM_MOUSEMOVE` to the window under the cursor.
- Mouse Y is BOTTOM-UP in LWJGL (`WindowsDisplay.transformY` =
  clientHeight - 1 - y) and Minecraft flips it back to top-down GUI
  coordinates (`height - Mouse.getEventY() * height / displayHeight - 1`).
  Net: a top-down screen point sent through `SendInput` lands on the same
  top-down GUI point. No manual inversion anywhere.
- `GuiContainer.theSlot` (SRG `field_147006_u`) is recomputed every frame
  in `drawScreen` via `isMouseOverSlot` - it is the ground truth for "what
  slot would a number key swap right now". The flow polls it (reflection,
  SRG name first) and treats it as the hover verifier.

## The three input layers (what each one is, verified)

These are NOT interchangeable; the mod deliberately spans all three
without ever replacing the third:

1. **OS input** (`SendInput`, helper MHOVER): a real event inserted into
   the Windows input stream - indistinguishable from hardware at the
   OS/window-message level. Used ONLY for cursor positioning, because
   Minecraft reads its mouse position from the real cursor state.
2. **Window messages** (`PostMessageW`, helper MKEY/MCHAR): messages
   delivered straight into the Minecraft window's queue - processed by
   LWJGL2's WndProc exactly like messages Windows generates for a
   physical key, but delivered without focus and without crossing the
   input stream. Used ONLY for keyboard events, where LWJGL2 treats
   posted and physical input identically (verified above).
3. **Minecraft networking** (the vanilla client): the mod NEVER builds a
   gameplay packet. Every C16/C0D/C09/C01 and every mode-2
   C0EPacketClickWindow is produced by unmodified vanilla code paths
   (`Minecraft.runTick`, `GuiContainer.checkHotbarKeys`,
   `EntityPlayerSP.closeScreen`, `GuiChat.keyTyped`,
   `PlayerControllerMP.windowClick`) that the helper's input merely
   triggers - transaction ids included.

The only mod-side packet-producing path left is the legacy `packet`
fallback mode (config `inputMode=packet`), and even that goes through
the vanilla controller calls.

## DPI and the SendInput coordinate space (helper 4.1.0)

- Minecraft 1.8.9 (javaw.exe 8, LWJGL2) does not declare DPI awareness
  itself; a launcher, a mod or a manifest can. Windows then lies
  DIFFERENTLY per awareness: unaware processes see virtualized
  coordinates, system-aware processes see physical primary-monitor
  coordinates, per-monitor-aware processes see physical everywhere. The
  helper must live in EXACTLY the pixel space the Minecraft WINDOW does.
  Helper 4.0.0 matched any non-zero parent awareness with
  `SetProcessDPIAware()` and reported a match just because a setter ran -
  but `SetProcessDPIAware()` only ever sets SYSTEM awareness, so a
  per-monitor parent silently degraded. Helper 4.1.0 selects by the
  window's EFFECTIVE awareness when queryable, applies the API that can
  express it, verifies by READBACK (HELLO carries pA/hA/wA/matched) and
  scopes coordinate operations in the window's own context when the
  contexts differ (see HELPER_PROTOCOL.md).
- `GetSystemMetrics(SM_*VIRTUALSCREEN)` in a DPI-unaware helper returns
  virtualized metrics, while `SendInput` interprets absolute coordinates
  over the PHYSICAL desktop (input is not virtualized). For a single
  uniform scale factor the two scalings cancel exactly
  (`target_v * physical / virtual == target_v * scale`), so the cursor
  lands on the right pixel; at most one pixel of rounding differs - which
  is exactly the 1 px slack the 4.1.0 MHOVER readback allows.
- **Mixed-DPI multi-monitor setups are the residual risk**: the
  virtualization base can differ between the monitor the metrics were
  taken for and the one the cursor lands on. The hover verification and
  the new post-move cursor readback are the safety nets - a cursor that
  lands wrong never verifies, the flow hard-aborts with nothing pressed
  (see the drift postmortem). Until this is proven on real hardware,
  treat mixed-DPI multi-monitor as UNVERIFIED, not as broken.

## Postmortem: the 4.2.1 ghost item (why v4.2.2 sends no command)

The live report on build 19 was precise: the flow did EVERYTHING - the
piece came off, landed in the hotbar, was selected, the command went out
on the macro key - and the piece was NEVER repaired. The same command,
typed by the PLAYER while holding the piece by hand, always repaired it.
The mod held the piece, the server said "repaired your item in hand" -
and the held item kept its damage.

Diagnosis (by elimination, on the live log): the three actions that make
up the automatic flow - the mode-2 swap, the held-item change (C09) and
the command (C01) - all land inside ONE server tick batch on a
custom-core server. The server's repair handler resolves "the item in
hand" from a snapshot that predates the held change: it repairs a ghost
of the pre-flow held slot and the sync overwrites nothing. The player's
own sequence works because their held change has a full round-trip to
settle before the command is even possible.

The fix that cannot race: send nothing. v4.2.2 ends the flow at the hold
- the piece sits in the player's hand, the PLAYER presses the macro key
(their own held change, their own timing) and the server sees exactly
what it sees for a human. The command stage, the reply matching, the
swap-back and the potion select were removed from both input modes; the
verified-hover safety chain, the guarded screens and the rollback paths
are unchanged.

## Postmortem: the 4.2.0-14 hover failure (the potion-effect GUI shift)

THE root cause of the months-long "cursor moves but no slot is hovered"
live failures, found 2026-12-03 by pixel-measuring the user's own
screenshot against the decompiled vanilla sources:

- **The bug**: `McPort.slotGuiPoint()` re-derived the container origin
  with `guiLeft = (width - 176) / 2`. But 1.8.9's `GuiInventory` extends
  `InventoryEffectRenderer`, whose `initGui` re-anchors the WHOLE
  container while ANY potion effect is active:
  `this.guiLeft = 160 + (this.width - this.xSize - 200) / 2` (the effect
  list is drawn at `guiLeft - 124`, so the container shifts RIGHT to make
  room). With Strength II running, every aim landed exactly 60 GUI px
  (120 real px at GUI scale 2) LEFT of the real helmet slot - on the
  vanilla "Strength II" potion panel, where no slot is ever hovered.
- **The live evidence** (framebuffer 1920x1137, GUI scale 2): the armor
  column's slot outlines measured at x 918..956 (helmet center 938,433 -
  matching guiLeft 452 to +/-2 px), the mod's aim at (816,434), and the
  cursor visibly sitting on the vanilla potion panel whose rect
  (guiLeft-124 .. guiLeft+16, guiTop .. +32 GUI) measured 656..936 x
  402..466 - the annotated cursor is inside it. The log said "the game
  shows no slot as hovered" (once "slot 6") and the verified hover
  correctly refused to press - the safety chain worked perfectly, the
  TARGET was wrong.
- **Why it resisted "change the GUI scale" advice**: the shift is
  proportional to the scale (160 - 200/2 = 60 GUI px at every scale), so
  no scale removes it. It also explains the intermittency across sessions:
  it only reproduces WITH an active effect (regen/strength from a fight or
  a splash).
- **The fix**: read `GuiContainer.guiLeft/guiTop`
  (`field_147003_i`/`field_147009_r`) from the LIVE screen instance -
  correct for effects, creative, resizes and any other layout by
  construction. The headless simulator models the shift independently
  (`SimGame.guiLeft` mirrors `InventoryEffectRenderer`), and the suite
  proves both directions: the fixed pipeline completes a repair with the
  effect active, and the OLD centering must fail SAFELY (no digit, no
  swap, cursor restored).

## Postmortem: the 3.0.0 exe-flow failure (live SkyPVP log)

Symptoms: every flow logged "could not confirm the hover (theSlot=...)" ->
"timed out waiting for: armor in hotbar 4" -> "nothing was moved", and the
player saw items from the main inventory jump into the hotbar. Three
stacked bugs:

1. **Screen-vs-client coordinates.** The exe's `MHOVER` posted
   `WM_MOUSEMOVE` with CLIENT coordinates; the mod computed the target in
   SCREEN coordinates (client origin included). With the window at screen
   (256, 23), every hover landed at client (1072, 397) - GUI-space (536,
   198) - the empty area right of the crafting grid, not the armor slot.
2. **The posted move never took effect.** The hover target drifted +23px
   per attempt (window movement between attempts), yet `theSlot` stayed a
   CONSTANT slot across five attempts - it tracked the player's real
   cursor, not the posted position. Even a correct client-coordinate
   `PostMessage` hover was therefore unreliable.
3. **"Continuing carefully".** The hover verifier only WARNED on timeout
   and pressed the digit anyway. The digit swapped whatever the REAL
   cursor hovered - an inventory slot - which is exactly "items from the
   inventory into the hotbar". The armor never moved, so the flow reported
   "nothing to undo" while the player's inventory had been shuffled.

Fixes (all in 4.0.0): `SendInput` cursor moves in screen coordinates
(protocol v4), targets anchored to the LIVE `Slot.xDisplayPosition` of the
open screen and recomputed per attempt, hover verification is a HARD
abort, and misfire detection after every digit press.

## Postmortem: the v1.x sword jump (packet mode)

Swapping armor with an OCCUPIED hotbar slot (mode 2) made vanilla move the
displaced hotbar item through `getFirstEmptyStack` - the held sword jumped
to "some other slot" and the flow lost track of it. Rule that came out of
it: only ever swap armor with a hotbar slot that is EMPTY in the
SERVER-SYNCED view; refuse cleanly ("no empty hotbar slot") before
clicking anything. The v2.x full-hotbar stash dance worked around it; v4
made the empty slot a precondition instead.

## Postmortem: 1.0.0 "loads but does not work"

The repair confirmation compared item damage against the LOCAL prediction;
the server's resync arrived later and the check never passed on some
servers. Lesson: success requires the server's synced view (chat reply
pattern or durability sync), never the local prediction. The reply
patterns became config (`successPattern` / `failurePatterns`) in 1.3.0
after a live server replied with an unexpected wording.

## Reobfuscation rules (ForgeGradle 2.1)

- Direct field/method references in mod code are reobfuscated to SRG names
  automatically - ALWAYS use them (`mc.gameSettings.keyBindsHotbar[i]`
  survives; a reflective `getField("keyBindsHotbar")` breaks in production).
- Reflection needs BOTH names: `ReflectionHelper.findField(Class,
  "field_147006_u", "theSlot")` - SRG for production, MCP for dev.
- Your own classes/methods keep their names; Minecraft references inside
  them become `func_XXXXX_x`. Verify with `javap -p` on the built jar.
- `Slot.xDisplayPosition` / `yDisplayPosition` / `slotNumber` and
  `GuiContainer.inventorySlots` are public; `guiLeft`/`guiTop` are
  protected (readable from a subclass - the guarded screens).

## CI facts

- Gradle 2.14.1 + ForgeGradle 2.1 need **Java 8**; the only reliable way on
  current runners is the `eclipse-temurin:8-jdk` container (the workflows
  pin it).
- The temurin container ships WITHOUT git, zip, curl, a host C compiler or
  mingw - install them in the first step (`apt-get install git zip unzip
  curl ca-certificates gcc gcc-mingw-w64-x86-64`). The host `gcc` is needed
  for the helper's mock build (`cc`).
- A push that ADDS a workflow file does not reliably trigger it; the next
  push works. `workflow_dispatch` (via API or the Actions UI) always works.
- The GitHub job-logs endpoint redirects to signed blob storage - do not
  send the Authorization header to the redirect target (403 signature
  error); follow the Location header without it.

## Headless-test facts (headless/)

- The real engine must stay Minecraft-free behind `GamePort`/`HelperLink`;
  the moment a Minecraft import sneaks back into `NativeFlow`, the test
  classpath breaks and that IS the test failing early - keep it that way.
- **log4j must not be an environment dependency**: CI containers keep
  their Gradle homes in unpredictable places, and the first CI run died
  hunting for a log4j-api jar. run.sh now compiles a ~40-line test stub
  (headless/stubs) and only uses a real jar when one turns up. The stub's
  Logger MUST be an INTERFACE - the compiled engine classes issue
  invokeinterface calls against log4j's interface, and a stub class fails
  with IncompatibleClassChangeError. `HEADLESS_FORCE_LOG4J_STUB=1` forces
  the fallback so it can be exercised anywhere.
- A simulated "restarted" helper must NOT re-arm its death counter
  (`SimLink.retired`) - a real restart yields a healthy process; re-failing
  after N commands made the rollback path fail a test that was correct.
- Wall-clock is fine: the flow already polls at 5 ms, so the whole
  16-scenario suite with 1 s timeouts runs in a few seconds. No tick
  simulation needed.
- The simulator is TWO layers, like the real machine: `WinPump` (the
  OS/LWJGL input layer - the thread message queue, the
  PeekMessage/TranslateMessage/DispatchMessage pump, the
  WindowsKeyboard retained-event merge and per-VK dedup) feeds
  `SimGame` (the vanilla runTick/keyTyped routing). Everything the fake
  exe posts goes through the pump - no test shortcut may skip it, or
  the suite stops exercising the exact input mechanics the live client
  runs. New input-behavior regressions should be pinned as raw-event
  assertions over `WinPump.rawEvents` (see the two pump scenarios).

## Environment / process rules

- The development sandbox resets every ~2 hours; `/home/z/my-project`
  survives, running processes and anything outside it do not.
- **Commit + push immediately after every milestone** (LuckPerms-style
  commit messages, authored as Abasing). Uncommitted work does not exist.
- The Gradle output pipe hang and the `.git` recovery procedure are in
  [TOOLCHAIN.md](TOOLCHAIN.md).

## v4.2.0 - the macro key (2026-12-03)

The user's design change: instead of the helper pressing T, typing
`/repair hand` and pressing Enter, the mod registers a repair-macro
keybind (default TAB) and the helper presses THAT - the mod itself sends
the command. One real key press replaces the whole typing chain, and the
WM_CHAR surface (TranslateMessage, the retained-event merge, the field
read-back) leaves the flow's critical path entirely.

### The verified send chain (every link pinned)

1. helper exe: `MKEY 0x9` -> `PostMessageW(WM_KEYDOWN, VK_TAB)` + 18 ms +
   `WM_KEYUP` (native/ArmorRepairHelper.c `postKey`; accepts any VK
   1..0xFE, so no helper change was needed).
2. WinPump (modeled 1:1, asserted): TranslateMessage synthesizes
   `WM_CHAR 0x09` for the KEYDOWN (neutral US state) and the pump
   dispatches it right after; WindowsKeyboard's retained-event merge
   absorbs it -> Minecraft receives ONE combined event
   (`key=15 down=1 char=9`). Pinned by raw-event assertions in both the
   pump scenario and the flow scenarios.
3. vanilla routing (MCP 9.19): with `currentScreen == null`, runTick's
   keyboard loop calls `KeyBinding.setKeyBindState` + `onTick` ->
   `pressTime++` on the macro keybind. With ANY screen open the screen's
   own `handleInput` drains the batch and the keybind is never ticked -
   a press while a screen is up is SWALLOWED, never queued. Pinned by
   the swallow assertion in the macro-keybind scenario.
4. mod drain (`RepairMacro.consumeAndSend`, ClientTickEvent Phase END -
   after runTick's own keybind polling): drains the burst, sends ONCE per
   tick-burst. The send is a bytecode-verified mirror of Forge 1.8.9
   `GuiScreen.sendChatMessage(msg, true)` (disassembled from the shipped
   forgeBin-1.8.9-11.15.1.2318 jar):
   `addToSentMessages` -> `if (ClientCommandHandler.instance
   .executeCommand(player, msg) == 0) player.sendChatMessage(msg)`; the
   handler returns 0 silently for unknown (server-side) commands, so
   `/repair hand` falls through to the same `C01PacketChatMessage` a
   typed line builds. The server cannot distinguish this from a player
   typing the command - it is the same packet from the same code.
5. verification (`MacroSend`): the drain records `{command, ms}` under a
   lock; the flow polls `arrivedAfter(fromMs, cfg.command)` - an exact
   string plus a timestamp floor. A press that never sends (rebound,
   mouse-bound, swallowed) or a command that changed under the flow
   (config reload) aborts the flow UNCONFIRMED with a clean rollback -
   the typed-field read-back's replacement, one level up.

### What was removed (the seam stays minimal)

`GamePort.chatFieldText`/`chatKeyVk` (+ the `GuiChat.inputField`
reflection in McPort), `HelperLink.type`/`pressEnter` (+ BridgeLink,
HelperBridge), `SimLink`'s typing fault knobs, `GuardedScreens.GuardedChat`,
`InputGuard.expectText`/`consumeChar`, the handler's chat swap in
`onGuiOpen`. The exe protocol keeps MCHAR and WinPump keeps modeling it -
the duplicate-character verdict (MCHAR is safe, the keyed-char design
doubles) stays pinned by the pump scenarios; the flow just no longer
routes through that surface.

### Residual races (documented, accepted)

- A player pressing the macro key mid-flow can send the command before
  the flow's own press; the marker cannot distinguish them (they ARE
  identical by design) and the confirmation still requires the server's
  reply / the durability sync. Same class as the pre-existing
  chat-reply race.
- One press = one send, per press (vanilla keybind semantics - like
  typing the command twice). The flow presses exactly once per attempt.

## v4.2.1 - the live 4.2.0-17 intensive run: a silent keybind and false hover refusals (2026-12-04)

The 4.2.0-17 intensive run (15 repair attempts + 5 diagnose runs, real
Windows 10 22H2, TLauncher + OptiFine M5 + 5zig Reborn b251 +
ModernKeyBinding 2.1.0) is the first dataset with enough repetition to
separate layers. Its verdict, layer by layer:

- THE COORDINATE PIPELINE IS PROVEN LIVE. `/armorrepair diagnose` PASS 5/5
  (`target=936,457`, readback exact, "MC confirmed container slot 5
  hovered"), every in-flow hover verify PASS (~60-90 ms settle),
  `WINRECT=0,23 1920x1137 desk=0,0 1920x1200` sane on every read, helper
  DPI `pA=1 hA=1 wA=1 matched=1`. The 4.3.0/4.1.0 root causes (potion
  shift, garbage rect, DPI mismatch) never reappeared.
- FAILURE A (15/15 repair flows): "the macro key press did not send
  \"/repair hand\" - nothing was confirmed (no send recorded)". The flow
  always reached the macro step (the "armor held" select verified - so
  no-screen posted keys DID tick keybinds seconds earlier), only the
  macro press was eaten between PostMessageW and `KeyBinding.onTick`.
  OptiFine/5zig/ModernKeyBinding patch exactly that surface; the
  environment is not debuggable from a log, and the flow must not depend
  on it.
- FAILURE B (~5% of hovers): "helper refused 'MHOVER 936 457': ERR MOVE
  936 457 960 591" - and the tails are the point: `960,591` is the
  cursor's parked pre-move position (mouseX 960 + mouseYBottomUp 568 +
  winRect.y 23), `1293,507`/`962,594` are where the player's hand had
  just moved it. SendInput only QUEUES the event; the immediate readback
  sampled before the system applied it (or while the player's own mouse
  was still moving). One refusal aborted the flow, and two rollbacks died
  on their own refusal - CATASTROPHIC with a manual-action note.

### The fixes

1. Helper 4.1.1 (no wire change): the MHOVER readback polls a bounded
   ~60 ms settle window instead of sampling exactly once. The arrival
   requirement is unchanged - a genuinely stuck cursor still answers
   `ERR MOVE`, now with the real post-window position.
2. The flow re-aims and retries a refused hover (`pressVerifiedDigit`),
   warn-logging the first refusal; refusals are counted into the abort
   message if the deadline expires. A refusal can no longer kill a
   rollback.
3. The macro step gets ONE direct-mirror fallback
   (`GamePort.directSendCommand`, McPort schedules on the client thread):
   the exact send the tick drain makes (addToSentMessages ->
   ClientCommandHandler gate -> sendChatMessage), re-checked against
   `MacroSend.arrivedAfter` first, presses drained before sending, and a
   600 ms suppression window makes the drain consume-only afterwards so
   a straggler keybind tick cannot double-send. The next flow's macro
   step drops a stale window. The fallback fires only when NOTHING was
   recorded in the window - a foreign send (config reload, another
   mod's send) still aborts unconfirmed with the full diagnostics, and
   the verification surface (`MacroSend` exact-string + timestamp) is
   unchanged: both paths record through the same marker.
4. The drain now records what it sees (`notePressTicked`,
   `notePressSwallowed(screen)`), so a persistent failure names the
   exact stage: "macro diagnostics: N keybind press(es) seen, M
   swallowed by an open screen (last by \"...\")" instead of a bare
   "no send recorded".

### Pinned by the headless suite (350 checks)

- 7b MACRO KEYBIND SILENT: the posted macro press never ticks the
  keybind (the live regression) - the fallback carries the flow, exactly
  one C01, and a straggler keybind tick after the fallback must NOT
  double-send.
- 7c MACRO FALLBACK REFUSED: fallback refused too - clean abort, nothing
  sent, stage diagnostics in the abort message.
- 7d HOVER REFUSAL TRANSIENT: the first two hovers answer the live
  "ERR MOVE <target> 960 591" text - the flow retries and completes
  exactly like a clean run.
- 7 MACRO PRESS SWALLOWED (re-contracted): the press ticks but the send
  never happens - the fallback sends the identical C01 once.
- 15 MACRO WRONG COMMAND (contract preserved): a foreign send recorded
  in the window is never confirmed and the fallback must NOT pile a
  second packet on top of it.

## v4.3.0 reserveHotbar - swapping with an OCCUPIED hotbar slot (2026-12-04)

The v4.0 rule ("armor only ever swaps with an EMPTY hotbar slot") existed
because vanilla mode-2 relocates a displaced item that cannot enter the
clicked slot through `InventoryPlayer.getFirstEmptyStack` - the live
"sword jumped to another slot and I was left hanging" report. The
reserved-slot feature deliberately ACCEPTS that relocation for ONE
configured slot: the player reserves hotbar slot 9 for exactly this
purpose and wants the armor there regardless of its content. The facts
that make it safe (all from the decompiled `Container.slotClick`, mode 2,
and verified in the headless simulator):

1. The displaced item goes through `addItemStackToInventory` (merge into
   stacks, then the first empty slot; hotbar 0-8 scanned before main
   9-35). It NEVER lands in the armor slot and is NEVER destroyed: with
   no empty slot anywhere the whole swap silently does NOTHING (the
   `flag` gate). So the flow's own guard is the relocation-target check:
   an occupied reserved slot requires at least one empty slot anywhere
   (snapshot check at planning + live `GamePort.hasEmptyInventorySlot()`
   re-check at press time). A completely full inventory refuses cleanly
   BEFORE anything is pressed.
2. The relocated item STAYS at its relocation target after the restore -
   the end state is "armor back on the body, reserved slot EMPTY, the
   displaced item one slot further". That is the feature's contract, not
   a bug; the restore swap itself is a pure two-way exchange (armor slot
   empty or same-type occupant, both verified vanilla paths).
3. A displaced item of the SAME armor type takes vanilla's direct
   two-way path (`slot.isItemValid` shortcut) into the armor slot - the
   packet-mode verify accepts "armor slot holds a same-type stack" as a
   successful swap, and the restore exchanges the two back. The exe-mode
   restore check is relaxed only in the reserved mode (same conclusion).
4. Diagnosis split for the reserved mode: a refused swap changes NOTHING
   anywhere (armor worn, reserved slot keeps its item), while a misfire
   (digit hit the slot under the player's moved cursor) ALWAYS changes
   the staging slot (the hovered slot's content lands in it). The pre-
   press staging content (`stageBeforePress`) makes the two cases
   distinguishable - "the server did not apply the swap" only fires when
   the slot is unchanged.

The click-safety invariant is mode-scoped: without a reservation, ZERO
relocations are still asserted (the old rule); with one, exactly the
expected relocation count is asserted
(`checkSafetyRelocationAware`), and the digit-press-over-verified-armor-
slot invariant is unchanged in both modes.

## v4.3.0 "Against The Odds" - HOLD instead of re-wearing on a failed repair (2026-12-04)

The user's request verbatim: everything worked, ONLY the repair failed -
do NOT re-wear the damaged piece, keep holding it, one clean red chat
line, the player takes over. The failure taxonomy that makes this
precise:

1. The HOLD path applies ONLY to the command stage - after the piece is
   verifiably in the staging slot and held: the server refusal, the
   permission denial, the macro send never confirmed (fallback refused /
   foreign command), and the reply timeout. Everything BEFORE the swap
   verified (helper death, hover/aim failures, a filled staging slot, a
   misfire) and the RESTORE itself (swap-back refused, occupied armor
   slot) still rolls back / escalates exactly as before.
2. Exclusions that keep the old contracts: /armorrepair test NEVER holds
   (the verdict needs the neutral end state - pinned by
   scenarioTestModeStillRollsBack), a cancelled flow never holds, a
   dead/disconnected player never holds (the catastrophic path already
   documents "the piece is in the staging slot"), and the hold requires
   armorInStage() to be true at failure time.
3. Exe mode marks the stage with `commandStageActive` around phases B+C;
   an Abort caught there runs `shouldHold` (config + not-test + not-
   cancelled + no player-death/interrupt marker + armorInStage) and
   returns a NativeResult with heldOnFailure=true and a "HELD: ..." note
   - cleanupQuietly still restores the cursor and closes screens, but
   rollback() never runs. The brain prints exactly ONE red line (no
   MANUAL warn on top). Packet mode routes the same failures through
   RepairBrain.routeCommandStageFailure -> finishHold.
4. Anti-loop: a held damaged piece is NOT worn, and the manual trigger
   only scans WORN armor - the flow cannot re-trigger on the piece it is
   holding; the cooldown still gates the next deliberate press.

Pinned by the suite: refusal/timeout/unrelated-line/
macro-failure scenarios assert the hold end state (piece in staging,
armor slot empty, held slot stays, heldOnFailure carried, exactly one
digit press); test-mode rollback pinned; the packet-mode driver runs the
REAL brain state machine end to end for hold and for the reserved slot.

## v4.4.1 - the v4.4.0 rewrite dropped the verified macro send (2026-12-06)

The three-mode commit rebuilt the semi/full send phase from scratch and
went back to BLIND macro key taps: `link.key(macroVk)` twice, no
MacroSend verification, no direct-mirror fallback, and the mapping taken
from the settings snapshot (`WinKeys.map(cfg.macroKeyCode)`) instead of
the live keybind. The v4.2.0-17 machinery (the verified marker, the
direct mirror, the suppression window, the stage diagnostics) stayed in
the tree - orphaned, referenced only by the drain-path scenarios - while
the flow that needed it most regressed to the exact failure shape that
machinery was built to fix: in an environment where the posted press
never ticks the keybind (OptiFine/5zig/mkb patch that surface), both taps
die silently, the flow watches the full repairWaitTicks for a repair that
cannot come and reports UNREPAIRED. A mouse-bound macro key had the same
dead end (one warn line, then the dead watch).

The fix restores the v4.2.1 discipline per send, twice per flow:

1. The send is a real macro key press whose landing is verified through
   the MacroSend marker within 450 ms (the drain ticks every 50 ms; the
   press lands within one or two). On expiry: a foreign send in the
   window (config reload, changed command) aborts unconfirmed - never
   confirmed, never piled on; otherwise the direct-mirror fallback sends
   the identical chat-Enter C01 once, and a refused fallback aborts with
   the drain's stage diagnostics. Abort = rollback = the piece goes back
   on the body UNREPAIRED - the honest failure, not a silent timeout.
2. The suppression window is cleared ONLY before the flow's FIRST send.
   The v4.2.1 contract ("one fallback send per window") has to survive
   two sends in one flow: tap 2 must never reopen the drain window over
   a straggler press from send 1's fallback. A tap-2 press consumed by a
   still-open window fails its own verification and recovers through the
   fallback after the window expires - one packet either way.
3. The LIVE binding (`port.macroKeyVk`) is read at send time - a rebind
   without a config reload can no longer send the command to a dead key
   (ARCHITECTURE.md already claimed this; the code now actually does it).
4. A mouse-bound macro key (`macroKeyVk() < 0`) sends directly through
   the mirror instead of warning and watching - the identical packet, no
   dead seconds. The directSendCommand fromMs is "now", so a previous
   flow's recorded send can never stand in for this one.

The ghost-item gap itself is untouched (750 ms, empirically set by the
4.2.1 failures): the first send's damage poll starts at the press, so a
fallback-carried send does not extend the gap, and the skip-the-second-
send rule is unchanged. Pinned by five new scenarios over the existing
fault surfaces (swallowMacroPress, eatMacroKeyEvents, refuseDirectSend,
macroSendOverride, macroKeyMouseBound): exactly one fallback C01 on a
dead press, zero packets with the fallback refused, the foreign command
aborts without a pile-on, the mouse-bound key repairs.
