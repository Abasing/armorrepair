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
- Forge 1.8.9 has **no outgoing chat event** (only
  `ClientChatReceivedEvent`; `ClientChatEvent` came much later). To make
  sure the typed command cannot be corrupted, the flow READS BACK the chat
  input field before pressing Enter instead of hooking the send path.

## LWJGL 2.9.4 input internals (verified against the shipped sources)

- Posted `WM_KEYDOWN`/`WM_KEYUP`/`WM_CHAR` messages DO arrive as normal
  Keyboard events: `WindowsDisplay.doHandleMessage` handles them and
  forwards to the Keyboard queue. **The lParam must carry the scancode**
  (bits 16-23) and extended flag (bit 24) - LWJGL maps the key back to an
  LWJGL keycode through `MapVirtualKey`'s scancode. Without it the key
  arrives with keycode 0.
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

## Environment / process rules

- The development sandbox resets every ~2 hours; `/home/z/my-project`
  survives, running processes and anything outside it do not.
- **Commit + push immediately after every milestone** (LuckPerms-style
  commit messages, authored as Abasing). Uncommitted work does not exist.
- The Gradle output pipe hang and the `.git` recovery procedure are in
  [TOOLCHAIN.md](TOOLCHAIN.md).
