# Windows live validation - the `/armorrepair test` runbook

The headless suite (228 checks, `headless/run.sh`) proves the flow logic
against a 1:1 model of every layer - the OS message queue, the LWJGL
`PeekMessage`/`TranslateMessage` pump, the WindowsKeyboard retained-event
merge, the vanilla 1.8.9 routing (see
[ENGINEERING_LOG.md](ENGINEERING_LOG.md) "LWJGL 2.9.4 input internals").
What a model cannot prove is the **live Windows delivery layer**: the real
helper exe process, `PostMessageW` reaching the real LWJGL window,
`SendInput` hover coordinates under the real desktop DPI. One successful
run of `/armorrepair test` on a real Windows client closes the remaining
"explicitly unverified" items in
[AUDIT_2026-12.md](AUDIT_2026-12.md) ("Not confirmed bugs"):

| Audit item (unverified) | Closed by live evidence of |
| --- | --- |
| PostMessageW key delivery | the inventory opening on its own (E), the command going out on its own from one macro key press (TAB) |
| SendInput cursor move | the armor piece swapping out and back (the hover verification only passes over the correct slot) |
| Uniform-DPI coordinates | a PASS at your display scaling (record it) |
| Mixed-DPI multi-monitor | a PASS with the second monitor attached (record per-monitor scaling) |
| Focus behavior | the flow completing with the window foregrounded |

Budget: **~10 minutes** including setup.

## 1. What you need

- A Windows 10/11 PC with a Minecraft **1.8.9 + Forge 11.15.1.2318-1.8.9**
  instance (Java 8 for the game).
- The mod jar from the latest release -
  <https://github.com/Abasing/armorrepair/releases/download/armorrepair-1.8.9-7/ArmorRepair-4.1.0-7.jar>
  (sha256 `46a5dcdfd6eb77f459911b340b7564c7521fa3d094325316f1256201e23f12e4`) -
  dropped into the instance's `mods\` folder. The helper exe is bundled in
  the jar and unpacks itself on first launch into
  `config\armorrepair\ArmorRepairHelper.exe`.
- A 1.8.9 server where your account can run the repair command (default
  `/repair hand`, e.g. Essentials). A **permission denial also counts as
  a PASS** - it proves the whole chain; only the final repair step needs
  the permission.
- Note: a singleplayer world is **not** a valid substitute - the
  integrated server answers "Unknown command", which is a *failure*
  pattern: the flow still exercises everything and rolls back, but the
  verdict line will read TEST FAILED.

## 2. Pre-flight (in game, one minute)

1. `/armorrepair status` - you want to see
   `input mode: exe - helper 4.0.0 running` and `debug: off`.
   - If it says the helper is NOT running: check whether your antivirus
     quarantined the unsigned
     `config\armorrepair\ArmorRepairHelper.exe` (Windows Defender
     sometimes does). Restore it, add an exclusion, then
     `/armorrepair restart`.
2. `/armorrepair debug on` (recommended): every chat line the client
   receives is then logged too - the server's reply to the repair command
   lands in `logs\latest.log` verbatim. (The flow's own trace is written
   to the log automatically, no switch needed - see step 5.)
3. Equip armor with damage on at least one piece (the test targets the
   most damaged one). Any armor; the flow repairs one piece.
4. Make sure **at least one hotbar slot is EMPTY** - it is the staging
   slot; the flow cleanly refuses without one ("no empty hotbar slot").
5. Stand somewhere safe; keep the Minecraft window foregrounded and
   visible for the whole flow (~2-5 s). Do not alt-tab mid-flow.

## 3. Run it

```
/armorrepair test
```

You should see, in order - each step is real OS-level input from the exe,
not mod-side calls:

1. the inventory opens by itself (the real E key), the cursor moves to
   the armor piece, the piece swaps into the empty hotbar slot, the
   inventory closes (C0D);
2. the hotbar selection jumps to the piece (the real digit key, C09);
3. the repair-macro key is pressed for real (TAB, one press) and the mod
   itself sends `/repair hand` - no chat opens, nothing is typed (C01);
4. the server repairs the piece (or answers with a denial);
5. the piece is swapped back onto your body and the previously held
   hotbar slot is re-selected.

The verdict arrives in chat, prefixed `[AR-TEST]` (green PASS / red
FAIL / aqua info).

## 4. PASS criteria (all of them)

- The verdict line reads **TEST PASS** (server repaired) or
  **TEST PASS (exe mode)** - or, without the repair permission,
  **TEST PASS ... only because this account lacks the repair
  permission** (chain proven, armor rolled back).
- The tested piece is back **on your body** - repaired (durability full)
  when the server repaired it, or with its original damage after a
  permission-denial pass.
- Your inventory is otherwise **exactly** as before: same items in the
  same slots, held slot unchanged (compare with the "before" screenshot).
- No screen is left open.

## 4b. The cursor-only diagnostic (v4.3.0): /armorrepair diagnose

Before running the full repair test on a machine where the hover fails,
run `/armorrepair diagnose` while standing in the world (no chest open,
nothing in hand). It opens the inventory with a real key press, moves the
REAL Windows cursor to the helmet slot through the repair flow's exact
pipeline, reads the game's own hovered-slot state, and closes everything -
WITHOUT pressing a digit, swapping an item or sending any command.

A PASS prints "Minecraft recognizes the helmet slot as hovered" and means
the coordinate chain is correct on that machine (GUI scale and potion
state included). A FAIL prints which layer disagreed; the log carries the
full chain under `[AR-DIAG]` (INFO level, no debug toggle needed):

- `chain mc=... screen=... windowId=... slot=5 expected=... guiScale=...
  guiW/H=... scaledW/H=... displayW/H=... mouseX/mouseYBottomUp=...
  guiLeft/guiTop=... slotPoint=...` - the Minecraft side, measured, with
  the LIVE container origin (potion-effect shift included);
- `winRect=... desk=...` - the Windows side (client rect + virtual
  desktop, read in the window's own DPI context);
- `computed target=...` - the pipeline output;
- `hover moved: cursorReadback=... cursorPhysical=...` - where Windows
  actually put the cursor;
- `verify slot=5 hovered=... settledMs=... result=PASS/FAIL` - the game's
  own answer.

Collect the log lines the same way as section 5 below (the pattern
`ArmorRepair|AR-TEST|AR-DIAG|...`). Running diagnose at GUI scale 1, 2 and
AUTO (and with/without an active potion effect) is the fastest way to
characterize a machine's coordinate behavior - it moves nothing.

## 4c. The reserved hotbar slot (v4.3.0): /armorrepair reserve

The reserveHotbar feature changes WHERE the armor stages during a repair:
`/armorrepair reserve 9` reserves hotbar slot 9, and the flow then swaps
the armor with THAT slot even when it holds an item - the vanilla
number-key swap relocates the displaced item to the first free inventory
slot (hotbar scanned first, then the main inventory), and after the
repair the swap-back leaves the reserved slot empty. Nothing else about
the flow changes: same verified hover, same digit press over the armor
slot, same macro key, same rollback discipline (a refused swap is a hard
abort with nothing moved).

Live verification checklist (enable with debug on for the narrative):

1. `/armorrepair reserve 9` - chat confirms the reservation.
2. Put any item into hotbar slot 9 (a potion, a sword - anything), keep at
   least one other slot free anywhere in the inventory.
3. Press the repair key twice (most damaged piece). Expected: the piece
   swaps into slot 9, the displaced item appears in the first free main
   inventory slot, the repair runs, the piece comes back and slot 9 ends
   EMPTY. The displaced item STAYS where it moved (by design - vanilla).
4. Fill the inventory completely (no free slot anywhere) with slot 9
   occupied: the flow must refuse with the clean red line ("...free one
   slot anywhere...") BEFORE opening the inventory - nothing pressed,
   nothing moved.
5. `/armorrepair reserve off` restores the v4.0 rule (an EMPTY hotbar slot
   is required) - one press must show the old refusal message.
6. With an active potion effect on (Strength etc.) repeat step 3 once -
   the reserved swap must behave identically (the aim reads the LIVE
   guiLeft/guiTop).

## 4d. "Against The Odds" - hold on a failed repair (v4.3.0): /armorrepair hold

Default ON. When a repair flow works up to the command stage but the
REPAIR itself does not happen (server refusal, permission denial, the
macro send never confirmed, or no reply within the timeout), the flow
does NOT put the damaged piece back on the body. It keeps holding it in
the staging hotbar slot, prints ONE clean red chat line with the reason
and the slot, restores the cursor and stops - you repair and re-equip
manually from that point. Failures BEFORE the command stage (helper
death, hover/swap problems) still roll back, and /armorrepair test still
rolls back for its verdict.

Live verification checklist:

1. `/armorrepair hold` - confirms the feature is on (green "enabled").
2. Trigger a repair while the account lacks the repair permission (or
   with an intentionally wrong `command` in the config, e.g. `/repairx`
   - the server answers "unknown command"). Expected: the piece lands in
   the staging slot, stays HELD there, the armor slot stays EMPTY and the
   red line names the reason and the slot.
3. Repair the held piece by hand (your usual command), wear it manually -
   nothing else of the flow interferes.
4. `/armorrepair hold off` - a failing repair rolls back onto the body
   again (the pre-4.3.0 behaviour).
5. `/armorrepair test` with hold ON and a refusing server: the verdict is
   FAIL and the piece is rolled back onto the body (a test never leaves
   the armor off).

## 5. Evidence to capture

The simulator cannot produce any of this - that is the point.

1. **Screenshots**: before (damaged armor, empty hotbar slot), during
   (the TAB flash if you catch it - the player list blinks for the hold
   duration), after (piece repaired and back on, inventory open and
   intact), and the full `[AR-TEST]` verdict.
2. **The log**: after the session, run in PowerShell (Start > PowerShell):

   ```powershell
   Select-String -Path "$env:APPDATA\.minecraft\logs\latest.log" `
     -Pattern "ArmorRepair|AR-TEST|TEST PASS|TEST FAILED|EXE flow|\[chat\]" |
     ForEach-Object { $_.Line } |
     Out-File "$env:USERPROFILE\Desktop\armorrepair-live-test.log" -Encoding utf8
   ```

   (multi-instance launchers: replace the path with the instance's
   `logs\latest.log`). The exe flow runs on the `ArmorRepair-Native`
   thread, so its lines are identifiable in `latest.log` as
   `[ArmorRepair-Native/...]`; the trace contains the helper exe start,
   the flow start (which piece, which staging slot), the server's reply
   confirmation, and the `=== TEST PASS / TEST FAILED ... ===` verdict
   marker. With debug on, every received chat line is there too
   (`[chat] type=...`).
3. **The environment** (one line each): Windows version, display scaling
   (Settings > System > Display, e.g. 125%), number of monitors and
   their individual scaling if different, windowed or fullscreen, server
   + repair plugin, whether the account has the repair permission,
   `/armorrepair status` output.
4. File it: attach the log + screenshots to the release page or open an
   issue titled `live validation <version>` so the result lands in the
   repository record.

## 6. Failure triage

| Verdict / symptom | Meaning | What to do |
| --- | --- | --- |
| TEST FAILED - helper unavailable: ... | the helper exe could not be started (missing, blocked) | check `config\armorrepair\ArmorRepairHelper.exe`, antivirus quarantine, `/armorrepair restart` |
| TEST FAILED - helper exe is unavailable ... re-equip it manually | the helper failed mid-flow AND the rollback restart failed (rare) | the chat note says where the armor is - this is the documented manual-action path |
| TEST FAILED - ... could not aim | the hover verification refused the position | run `/armorrepair diagnose` FIRST - the `[AR-DIAG]` lines name the disagreeing layer. Known fixed root causes: the 4.2.0-14 potion-effect GUI shift (fixed by reading the live `guiLeft`, 4.3.0) and the uninitialized POINT in the helper's WINRECT (fixed 4.2.0-14 build). Since 4.2.1 a transient `ERR MOVE <target> <parked cursor>` refusal is retried automatically ("the helper refused the hover (...) - re-aiming and retrying" in the log) - seeing this verdict means the refusals persisted past the deadline; the message counts them. If diagnose FAILs with "the cursor reached the target but Minecraft maps it onto no slot", record GUI scale + display scaling + a screenshot - that is live coordinate data |
| TEST FAILED - helper refused 'MHOVER <garbage>': ERR SEND / implausible WINRECT reply / computed a hover target outside the Minecraft window | the window rect read was garbage - root-caused in build 14 to the helper's own uninitialized POINT handed to ClientToScreen (builds 9/13 live: origins -1141504368/-1091305472 drifting per query while keys still worked); the layers refuse it and the full geometry is in the message | build 14 fixes the source of the garbage and re-discovers the window automatically - retest with the latest build; if the message repeats, attach the log (the geometry numbers identify the machine) and run from a freshly launched game |
| TEST FAILED - the macro key press did not send the command | the macro press never resulted in a send AND the v4.2.1 direct-mirror fallback was refused too (a screen was open at send time, or the client thread is gone) | the abort now carries "macro diagnostics: N keybind press(es) seen, M swallowed by an open screen (last by ...)" - 0 presses seen = the posted key never ticked the keybind (OptiFine/5zig/ModernKeyBinding patch that surface; the flow then repairs through the direct-mirror fallback automatically, so seeing this verdict at all means the fallback was ALSO refused - check what screen was open and retest standing still); presses seen but swallowed = something opened a screen mid-flow |
| TEST FAILED - no server reply | the server's reply line matched neither the success nor the failure patterns | copy the server's exact reply line into `successPattern` (or `failurePatterns`) in `config\armorrepair.cfg`, `/armorrepair reload`, retest |
| TEST FAILED - the staging slot is no longer empty / MANUAL ACTION NEEDED | something changed the inventory mid-flow (a real pickup) - the safety net refused to press | the chat note says where the armor is; this is the designed containment, not a defect - retest standing still |
| "Unknown command" answer (e.g. singleplayer) | the chain worked but there is no repair command to confirm | use a server that has the repair command |

## 7. What a PASS proves, end to end

Every gameplay packet of the flow is produced by unmodified vanilla code
triggered by real OS input: C16/C0D by the E key through runTick and the
GUI close path, the mode-2 C0E swap by the digit key over the
hover-verified slot, C09 by the digit key, C01 by the mod's chat-Enter
mirror after one real macro key press (TAB) - the exact chain the
headless suite models (`WinPump` + `SimGame`), now executed by the real
`lwjgl64.dll` pump, the real message queue and the real helper exe on a
real desktop. Record the version line from `/armorrepair status` with the
evidence.

## 8. Explicitly unverified configurations (do not claim these work)

The headless simulator and the mock protocol tests cannot produce real
Windows cursor behavior - a green suite is NOT live proof. What remains
explicitly UNVERIFIED until someone runs it on real hardware:

- mixed-DPI multi-monitor setups (different scaling per monitor), and
  Windows display scaling levels other than 100% (125%, 150%) - the
  DPI-awareness matching is verified by readback in the helper, but the
  end-to-end cursor landing has only been exercised live at the reporter's
  configuration;
- a per-monitor-DPI-aware Minecraft JVM (the live reporter's JVM reported
  a non-zero awareness; how the launcher set it is launcher-dependent);
- negative virtual-desktop origins (the math is unit-tested via DIAGNORM,
  but no live machine with a left/above primary monitor has run the flow);
- fullscreen-exclusive vs borderless vs windowed differences beyond what
  the live reporter used;
- GUI scales other than the ones the reporter used - run
  `/armorrepair diagnose` at each scale; it moves nothing.

Anything documented as PASS must come from a real live session with the
log + screenshots per section 5.
