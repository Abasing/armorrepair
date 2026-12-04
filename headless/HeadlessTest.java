package net.zaminmc.armorrepair.helper;

import java.util.ArrayList;
import java.util.List;

import net.zaminmc.armorrepair.RepairBrain;

/**
 * THE HEADLESS LIVE TEST - runs the REAL exe-flow engine ({@link NativeFlow},
 * the exact class that ships in the jar) end to end against the
 * {@link SimGame} vanilla-mechanics simulator, through every scenario that
 * ever failed live:
 *
 *   1. happy path            - server repairs + chat reply
 *   2. durability sync       - server repairs without any reply line
 *   3. permission denial     - rollback, the chain itself proven
 *   4. server refusal        - rollback on a failure-pattern reply
 *   5. silent server         - timeout rollback
 *   6. HOVER DRIFT           - the v3 live bug: wrong coordinates must mean
 *                              a hard abort, never a pressed digit
 *   7. MACRO PRESS SWALLOWED - the macro key press ticks the keybind but
 *                              the send never happens (another mod, focus):
 *                              the v4.2.1 direct-mirror fallback sends the
 *                              identical C01 once and the flow completes
 *  7b. MACRO KEYBIND SILENT - THE LIVE 4.2.0-17 REGRESSION: the posted
 *                              key press never ticks the keybind at all
 *                              (15/15 flows, "no send recorded"); the
 *                              fallback must carry the flow, and a
 *                              straggler keybind tick afterwards must NOT
 *                              double-send the C01
 *  7c. MACRO FALLBACK REFUSED - the fallback is refused too: clean abort
 *                              with the stage diagnostics, NOTHING sent
 *  7d. HOVER REFUSAL TRANSIENT - the helper answers the live "ERR MOVE
 *                              <target> <parked cursor>" refusal: the flow
 *                              must re-aim and retry, never die on the
 *                              first refusal (two live CATASTROPHICs)
 *   8. helper dies mid-flow  - restart + rollback through the exe
 *   9. player dies mid-flow  - catastrophic path with a manual-action note
 *  10. brain-level gating    - piece selection, no-empty-hotbar refusal
 *  11. STAGING OCCUPIED      - a pickup fills the staging slot before the
 *                              unequip digit: hard abort, NOTHING pressed,
 *                              the foreign item never displaced
 *  12. RESTORE SLOT OCCUPIED - the armor slot is filled again before the
 *                              restore digit: no press, no displacement,
 *                              manual-action note
 *  13. UNRELATED SUCCESS LINE- a success-looking chat line that arrives
 *                              before the command was sent must NOT confirm
 *                              anything (the reply queue is cleared right
 *                              before the macro key press)
 *  14. PUMP SEMANTICS        - the OS/LWJGL layer itself (WinPump): the
 *                              merged key events (T, TAB, E), the WM_CHAR-only
 *                              typing, the per-VK auto-repeat dedup, and
 *                              the rejected keyed-char design doubling
 *                              every character - the source-level verdict
 *                              on PostMessageW/TranslateMessage/WM_CHAR,
 *                              pinned as assertions
 *  15. MACRO WRONG COMMAND   - the drain sends a DIFFERENT command (a
 *                              mid-flow config reload): the exact-string
 *                              verification refuses to confirm it; the
 *                              flow aborts unconfirmed and rolls back
 *  16. MACRO KEYBIND         - the v4.2.0 macro end to end: one TAB press,
 *                              one merged event, one C01, no chat screen
 *                              ever opened by the flow, drain semantics
 *  17. DIAGNOSE              - the v4.3.0 cursor-only diagnostic: the real
 *                              pipeline aims the (shifted!) helmet slot, the
 *                              game must recognize slot 5 as hovered, and
 *                              NOTHING may be pressed, swapped or sent
 *
 * The click-safety invariant is asserted after EVERY scenario: a digit key
 * may only ever be pressed while the game itself reports the TARGET armor
 * slot as hovered, and nothing but the staging slot and the armor slot may
 * ever change.
 *
 * Run:  bash headless/run.sh   (exit 0 = all green)
 */
public final class HeadlessTest {

    private static int checks;
    private static int failures;
    private static final List<String> failureLines = new ArrayList<String>();

    public static void main(String[] args) throws Exception {
        System.out.println("== ArmorRepair headless live test ==");
        System.out.println("real engine: NativeFlow + InputGuard + WinKeys + RepairBrain"
                + " (the classes from build/classes/main, no stubs of the flow logic)\n");

        scenarioHappyChatReply();
        scenarioGarbageWinRect();
        scenarioPotionEffectShift();
        scenarioPotionShiftLegacyCentering();
        scenarioHappyDurabilitySync();
        scenarioPermissionDenied();
        scenarioServerRefusal();
        scenarioTestModeStillRollsBack();
        scenarioSilentServer();
        scenarioHoldPacketMode();
        scenarioReservedPacketMode();
        scenarioHoverDrift();
        scenarioMacroSwallowed();
        scenarioMacroKeybindNeverTicks();
        scenarioMacroFallbackRefused();
        scenarioHoverRefusalTransient();
        scenarioHelperDiesMidFlow();
        scenarioPlayerDiesMidFlow();
        scenarioStagingOccupiedAtPress();
        scenarioRestoreSlotOccupied();
        scenarioReservedSlotHappy();
        scenarioReservedSlotNoRoom();
        scenarioReservedSlotRefusedSwap();
        scenarioUnrelatedSuccessLine();
        scenarioPumpSemantics();
        scenarioMacroWrongCommand();
        scenarioMacroKeybind();
        scenarioDiagnoseHover();
        scenarioBrainGating();

        System.out.println();
        for (String f : failureLines) {
            System.out.println("FAILED: " + f);
        }
        System.out.println();
        System.out.println(failures == 0
                ? "== ALL " + checks + " CHECKS PASSED =="
                : "== " + failures + " OF " + checks + " CHECKS FAILED ==");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------ scenarios

    /** Captures the single result a flow produces. */
    private static final class Capture implements NativeFlow.Listener {
        RepairBrain.NativeResult result;

        public void onNativeFinished(RepairBrain.NativeResult r) {
            this.result = r;
        }
    }

    private static void scenarioHappyChatReply() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, true);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("happy: success", r != null && r.success);
        check("happy: helmet repaired and equipped",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 0);
        check("happy: staging hotbar slot empty again", game.slots[44] == null);
        check("happy: held slot is the splash potion (hotbar 1)", game.currentItem == 1);
        check("happy: exactly one command reached the server",
                game.serverReceived.size() == 1 && "/repair hand".equals(game.serverReceived.get(0)));
        check("happy: vanilla open packet sent by the real E-key path",
                hasEvent(game, "C16 OPEN_INVENTORY"));
        check("happy: vanilla close packet sent (twice: after unequip and re-equip)",
                countEvents(game, "C0D CloseWindow(0)") == 2);
        check("happy: held-item packets (C09) sent by the real digit path",
                hasEvent(game, "C09 held 8") && hasEvent(game, "C09 held 1"));
        check("happy: command packet (C01) built by the chat-Enter mirror path",
                hasEvent(game, "C01 ChatMessage \"/repair hand\""));
        check("happy: the flow NEVER opened the chat (v4.2.0: no chat screen at all)",
                countEvents(game, "open chat") == 0);
        check("happy: exactly ONE macro key press, arriving as ONE merged TAB event"
                        + " (key=15 down=1 char=9)",
                countRawEvents(link, "key=15 down=1") == 1
                        && hasRawEvent(link, "key=15 down=1 char=9"));
        check("happy: no standalone keycode-0 event was ever delivered (the flow"
                        + " types nothing)",
                countRawEvents(link, "key=0 down=1") == 0);
        checkSafety(game, 5, "happy");
        checkUntouched(game, "happy");
        game.shutdown();
    }

    /**
     * THE LIVE 4.1.0/4.2.0-13 WINDOWS REGRESSION: the helper's WINRECT
     * reported garbage client origins (-1141505040 / -1091305472, drifting
     * per query) while the same HWND still delivered the key posts, so the
     * flow aimed the cursor at MHOVER -1141504368 910 and the real
     * helper's SendInput bounds check refused it ("ERR SEND"). Root cause
     * (found in build 14): readWindowRect handed an UNINITIALIZED POINT to
     * ClientToScreen, which transforms the point it is given - the helper
     * converted its own stack garbage into the client origin; the fix
     * initializes the POINT, and the native protocol test now runs the
     * real conversion path with an uninitialized-point tripwire. The
     * layers must STILL refuse such geometry BEFORE anything can move:
     *   - helper side: rectSane bounds the read to the virtual desktop and
     *     re-discovers the window once, and an insane read answers
     *     "ERR RECT <values>" instead of a usable rect;
     *   - mod side: HelperBridge.rectPlausible rejects the reply;
     *   - aim time: hoverTarget refuses a target outside its own client
     *     rect and puts the full geometry into the abort message.
     * NOTHING may move, no digit may be pressed, no command may reach the
     * server, and the failure text must carry the refused coordinates.
     */
    private static void scenarioGarbageWinRect() throws Exception {
        // unit: the mod-side plausibility gate
        check("garbage rect: the live -1141505040 signature is rejected",
                !HelperBridge.rectPlausible(-1141505040, 437, 1920, 1080));
        check("garbage rect: sane maximized window accepted",
                HelperBridge.rectPlausible(0, 0, 1920, 1080));
        check("garbage rect: origin beyond the 16-bit desktop rejected",
                !HelperBridge.rectPlausible(-70000, 0, 1920, 1080));
        check("garbage rect: size beyond the 16-bit desktop rejected",
                !HelperBridge.rectPlausible(0, 0, 70000, 1080));
        check("garbage rect: zero size rejected",
                !HelperBridge.rectPlausible(0, 0, 0, 1080));

        // flow level: garbage fed through the link - the hover must be
        // refused by the simulated SendInput layer and the flow must die
        // safely with the coordinates in the message
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        link.winRectOverride = new int[]{-1141505040, 437, 1920, 1080, 0};
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, true);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("garbage rect: flow failed", r != null && !r.success);
        check("garbage rect: the refusal names the MHOVER line and ERR SEND",
                r != null && r.failReason != null && r.failReason.contains("MHOVER")
                        && r.failReason.contains("ERR SEND"));
        check("garbage rect: a hover WAS attempted (the refusal is the guard)",
                anyStartsWith(link.sent, "hover -"));
        check("garbage rect: NO digit was ever pressed in the inventory",
                game.digitPressesInInventory.isEmpty());
        check("garbage rect: no held-item packet (C09) ever sent",
                countEvents(game, "C09 held") == 0);
        check("garbage rect: no /repair hand ever sent",
                !hasEvent(game, "C01 ChatMessage \"/repair hand\""));
        check("garbage rect: armor stayed equipped",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET);
        check("garbage rect: staging hotbar slot untouched", game.slots[44] == null);
        checkUntouched(game, "garbage rect");
        game.shutdown();
    }

    /**
     * THE LIVE 4.2.0-14 WINDOWS REGRESSION (the actual hover-failure root
     * cause, confirmed by pixel measurement on the user's screenshot):
     * vanilla 1.8.9 GuiInventory extends InventoryEffectRenderer, whose
     * initGui re-anchors the whole container RIGHT while ANY potion effect
     * is active (guiLeft = 160 + (width - xSize - 200) / 2; the effect list
     * is drawn at guiLeft - 124). The old slotGuiPoint re-derived
     * (width-176)/2, so with Strength II running every aim landed 60 GUI px
     * left of the real helmet slot - on the vanilla "Strength II" potion
     * panel, where no slot is ever hovered. Live numbers: framebuffer
     * 1920x1137 at GUI scale 2, real helmet center (938,433), mod aim
     * (816,434); the game said "no slot as hovered" and the safety chain
     * (correctly) refused to press. The shift scales with the GUI scale,
     * which is why changing the scale never fixed it.
     *
     * The simulator models the shift INDEPENDENTLY (SimGame.guiLeft), and
     * this scenario proves the fixed pipeline lands the verified hover on
     * the REAL (shifted) slot and completes the repair with the effect on.
     */
    private static void scenarioPotionEffectShift() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.potionEffects = true;   // Strength II is running (the live condition)
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, true);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("potion shift: success with the effect active", r != null && r.success);
        check("potion shift: the container really is re-anchored (shifted right)",
                game.guiLeft() == 160 + (SimGame.GUI_W - 176 - 200) / 2);
        check("potion shift: helmet repaired and equipped",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 0);
        check("potion shift: every inventory digit was pressed over the REAL"
                        + " (shifted) helmet slot",
                game.digitPressesInInventory.size() == 2
                        && game.digitPressesInInventory.get(0)[1] == 5
                        && game.digitPressesInInventory.get(1)[1] == 5);
        check("potion shift: exactly one command reached the server",
                game.serverReceived.size() == 1);
        checkSafety(game, 5, "potion shift");
        checkUntouched(game, "potion shift");
        game.shutdown();
    }

    /**
     * The deliberately-wrong-transform companion of
     * {@link #scenarioPotionEffectShift()}: the port answers with the OLD
     * pre-fix (width-176)/2 centering while the container is really
     * re-anchored - exactly what production did before the fix. The hover
     * then lands on the vanilla potion panel (no slot hovered), and the
     * flow must fail SAFELY: hard abort, no digit pressed, nothing moved,
     * nothing sent, cursor restored, screen closed. A wrong coordinate
     * transform must make this suite fail the flow - never pass it.
     */
    private static void scenarioPotionShiftLegacyCentering() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.potionEffects = true;
        game.legacyCentering = true;   // the old, wrong slotGuiPoint arithmetic
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, true);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("legacy centering: flow failed", r != null && !r.success);
        check("legacy centering: the failure is the verified-hover guard",
                r != null && r.failReason != null && r.failReason.contains("could not aim"));
        check("legacy centering: NO digit was ever pressed in the inventory",
                game.digitPressesInInventory.isEmpty());
        check("legacy centering: no held-item packet (C09) ever sent",
                countEvents(game, "C09 held") == 0);
        check("legacy centering: no /repair hand ever sent",
                !hasEvent(game, "C01 ChatMessage \"/repair hand\""));
        check("legacy centering: armor stayed equipped",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET);
        check("legacy centering: staging hotbar slot untouched", game.slots[44] == null);
        check("legacy centering: the player's cursor was restored",
                game.cursorX == 600 && game.cursorY == 400);
        check("legacy centering: no screen left open",
                game.screen == SimGame.SCREEN_NONE);
        checkUntouched(game, "legacy centering");
        game.shutdown();
    }

    private static void scenarioHappyDurabilitySync() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.serverDelayMs = 40;
        // REPAIR_HELD already syncs durability; make the chat reply invisible
        // to the success pattern by... it matches, so instead verify the
        // durability-drop confirmation path explicitly: silent REPLY but
        // repaired item. Simplest faithful form: the server repairs and
        // never pushes a chat line (some cores do exactly that).
        game.serverMode = SimGame.ServerMode.SILENT;
        // ... but SILENT does not repair either. Repair WITHOUT a reply:
        game.serverMode = SimGame.ServerMode.REPAIR_HELD;
        // emulate a core that repairs without chatting by swallowing pushes:
        // easiest - set the success pattern to something that never matches
        // and rely on the durability drop (the server still pushes, but the
        // flow must confirm via damage before the reply is even read).
        // -> handled by using a brain with an empty success pattern.
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        RepairBrain brain = brainWithSuccessPattern(160, "");
        NativeFlow flow = new NativeFlow(brain, game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("durability sync: success", r != null && r.success);
        check("durability sync: confirmed by the durability drop",
                r != null && r.sawDurabilityDrop);
        check("durability sync: helmet repaired and equipped",
                game.slots[5] != null && game.slots[5].damage == 0);
        checkSafety(game, 5, "durability sync");
        checkUntouched(game, "durability sync");
        game.shutdown();
    }

    private static void scenarioPermissionDenied() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.serverMode = SimGame.ServerMode.PERMISSION_DENIED;
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        // v4.3.0: a permission denial in a TEST flow still rolls back (the
        // verdict needs a neutral end state); a REAL repair would HOLD the
        // piece (see scenarioHoldOnServerRefusal).
        NativeFlow flow = new NativeFlow(brainTest(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("permission: flow failed", r != null && !r.success);
        check("permission: counts as permission-pass (the chain works)",
                r != null && r.permissionPass);
        check("permission: armor rolled back damaged",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 200);
        check("permission: command still reached the server",
                game.serverReceived.contains("/repair hand"));
        check("permission: held slot restored", game.currentItem == 0);
        checkSafety(game, 5, "permission");
        checkUntouched(game, "permission");
        game.shutdown();
    }

    /**
     * v4.3.0 "Against The Odds": a server REFUSAL at the command stage
     * HOLDS the piece - no re-wear, no held restore, no potion select. The
     * staging slot keeps the damaged piece, the armor slot stays empty, and
     * the result carries heldOnFailure so the brain prints the red line.
     */
    private static void scenarioServerRefusal() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.serverMode = SimGame.ServerMode.REFUSE;
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("refusal: flow failed", r != null && !r.success);
        check("refusal: not a permission pass", r != null && !r.permissionPass);
        check("refusal: HOLDING - the damaged piece stays in the staging slot",
                game.slots[44] != null && game.slots[44].id == SimGame.HELMET
                        && game.slots[44].damage == 200);
        check("refusal: the armor slot is EMPTY (the piece was NOT re-worn)",
                game.slots[5] == null);
        check("refusal: the held slot STAYS on the staging slot",
                game.currentItem == 8);
        check("refusal: the result carries heldOnFailure + the HELD note",
                r != null && r.heldOnFailure && r.note != null
                        && r.note.startsWith("HELD"));
        check("refusal: exactly ONE digit press (no swap-back)",
                game.digitPressesInInventory.size() == 1);
        check("refusal: the command reached the server",
                game.serverReceived.contains("/repair hand"));
        checkSafety(game, 5, "refusal");
        checkUntouched(game, "refusal");
        game.shutdown();
    }

    private static void scenarioSilentServer() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.serverMode = SimGame.ServerMode.SILENT;
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(20), game, link, 0, 8, 0,   // 1 s timeout
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("silent: flow failed on the timeout", r != null && !r.success
                && r.failReason != null && r.failReason.contains("no server reply"));
        check("silent: HOLDING the damaged piece (no re-wear)",
                game.slots[44] != null && game.slots[44].id == SimGame.HELMET
                        && game.slots[44].damage == 200);
        check("silent: the armor slot is EMPTY", game.slots[5] == null);
        check("silent: the held slot STAYS on the staging slot",
                game.currentItem == 8);
        check("silent: heldOnFailure carried",
                r != null && r.heldOnFailure);
        checkSafety(game, 5, "silent");
        checkUntouched(game, "silent");
        game.shutdown();
    }

    /**
     * The /armorrepair test contract is UNCHANGED by the v4.3.0 hold: a
     * test flow still rolls back on a server refusal (the verdict needs a
     * neutral end state - a diagnostic must never leave the armor off).
     */
    private static void scenarioTestModeStillRollsBack() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.serverMode = SimGame.ServerMode.REFUSE;
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brainTest(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("test rollback: flow failed", r != null && !r.success);
        check("test rollback: no permission pass", r != null && !r.permissionPass);
        check("test rollback: NOT held - the piece is BACK ON THE BODY",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 200);
        check("test rollback: staging slot empty again", game.slots[44] == null);
        check("test rollback: held slot restored", game.currentItem == 0);
        check("test rollback: heldOnFailure NOT set", r != null && !r.heldOnFailure);
        checkSafety(game, 5, "test rollback");
        checkUntouched(game, "test rollback");
        game.shutdown();
    }

    /**
     * v4.3.0 hold, driven through the REAL RepairBrain packet-mode state
     * machine (the legacy fallback path): a server refusal at the command
     * stage holds the piece - exactly one swap ever clicked, no re-wear,
     * the red hold line printed through Output.chatLine.
     */
    private static void scenarioHoldPacketMode() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.serverMode = SimGame.ServerMode.REFUSE;
        PacketDriver out = new PacketDriver(game);
        RepairBrain brain = brain(160);
        String reason = brain.requestManualRepair(simSnapshot(game), out, false);
        check("packet hold: flow started", reason == null);
        runPacketFlow(brain, game, out);
        check("packet hold: flow ended", !brain.isBusy());
        check("packet hold: exactly ONE swap was ever clicked (no swap-back)",
                out.swaps == 1);
        check("packet hold: the damaged piece stays in the staging slot",
                game.slots[44] != null && game.slots[44].id == SimGame.HELMET
                        && game.slots[44].damage == 200);
        check("packet hold: the armor slot is EMPTY (no re-wear)",
                game.slots[5] == null);
        check("packet hold: the held slot STAYS on the staging slot",
                game.currentItem == 8);
        check("packet hold: the red hold line was printed",
                hasChatLine(out, "fail", "HELD in your hand"));
        game.shutdown();
    }

    /**
     * The v4.3.0 reserveHotbar through the REAL packet-mode brain, end to
     * end: the occupied reserved slot is used as staging, the displaced
     * item relocates (vanilla mode-2), the server repairs the held piece
     * and the restore empties the reserved slot again.
     */
    private static void scenarioReservedPacketMode() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.slots[44] = new SimGame.Stack(777, 1, 0, 0);   // junk in reserved slot 9
        PacketDriver out = new PacketDriver(game);
        RepairBrain brain = brainReservedPacket(160, 9);
        String reason = brain.requestManualRepair(simSnapshot(game), out, false);
        check("packet reserve: flow started", reason == null);
        runPacketFlow(brain, game, out);
        check("packet reserve: flow ended", !brain.isBusy());
        check("packet reserve: exactly TWO swaps (unequip + re-equip)",
                out.swaps == 2);
        check("packet reserve: the helmet is repaired and back on the body",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 0);
        check("packet reserve: the reserved slot is EMPTY again",
                game.slots[44] == null);
        check("packet reserve: the displaced item relocated to container slot 18",
                game.slots[18] != null && game.slots[18].id == 777);
        check("packet reserve: heal potion selected at the end",
                game.currentItem == 1);
        check("packet reserve: the success line was printed",
                hasChatLine(out, "success", "Repaired helmet"));
        checkUntouched(game, "packet reserve");
        game.shutdown();
    }

    /**
     * THE v3 LIVE BUG, as a permanent regression test: when the hover lands
     * on the wrong slot (drifting coordinates, moved window, wrong math),
     * the flow must HARD ABORT - never press the digit, never touch any
     * item. In 3.0.0 this exact situation swapped inventory items into the
     * hotbar on the live server.
     */
    private static void scenarioHoverDrift() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        link.hoverDriftX = 36;   // every hover lands one cell off
        link.hoverDriftY = 36;
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("drift: flow failed", r != null && !r.success);
        check("drift: hard abort message names the aim failure",
                r != null && r.failReason != null && r.failReason.contains("could not aim"));
        check("drift: NOTHING was pressed, NOTHING was moved",
                game.digitPressesInInventory.isEmpty() && game.slots[44] == null);
        check("drift: armor never left the body",
                game.slots[5] != null && game.slots[5].damage == 200);
        check("drift: no command was sent", game.serverReceived.isEmpty());
        check("drift: the failed flow still closed its screen",
                game.screenKind() == GamePort.SCREEN_NONE);
        checkUntouched(game, "drift");
        game.shutdown();
    }

    /**
     * THE v4.2.0 MACRO FAILURE MODE (recoverable since v4.2.1): the macro
     * key press TICKS the keybind but the send never happens (rebound
     * key, another mod consuming the keybind action, a focus oddity).
     * v4.2.0 died here ("nothing was confirmed"); v4.2.1 falls back to
     * ONE direct client-thread send of the same chat-Enter mirror -
     * exactly one C01, verified through the same MacroSend marker, the
     * flow completes with nothing else changed.
     */
    private static void scenarioMacroSwallowed() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        game.swallowMacroPress = true;   // the press ticks, the drain never sends
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("macro swallowed: the flow SUCCEEDS through the direct mirror",
                r != null && r.success);
        check("macro swallowed: exactly ONE command reached the server",
                game.serverReceived.size() == 1
                        && "/repair hand".equals(game.serverReceived.get(0)));
        check("macro swallowed: the C01 went out through the direct-mirror fallback",
                hasEvent(game, "C01 ChatMessage \"/repair hand\" (direct-mirror fallback)"));
        check("macro swallowed: the drain itself never sent (no MACRO send event)",
                !hasEvent(game, "MACRO send"));
        check("macro swallowed: helmet repaired and equipped",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 0);
        check("macro swallowed: staging slot empty again", game.slots[44] == null);
        checkSafety(game, 5, "macro swallowed");
        checkUntouched(game, "macro swallowed");
        game.shutdown();
    }

    /**
     * THE LIVE 4.2.0-17 WINDOWS REGRESSION (15/15 flows died at the macro
     * step with "no send recorded"): the posted macro key press NEVER
     * ticks the keybind - every GUI-consumed exe input lands (E, digits),
     * the no-screen armor-held select lands, but the macro TAB press is
     * eaten between PostMessage and KeyBinding.onTick (OptiFine/5zig/mkb
     * patch that exact surface). The v4.2.1 direct-mirror fallback must
     * carry the flow - and a straggler keybind tick AFTER the fallback
     * sent must be consumed by the drain WITHOUT a second C01.
     */
    private static void scenarioMacroKeybindNeverTicks() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        final SimLink link = new SimLink(game);
        game.eatMacroKeyEvents = true;   // the posted press never ticks the keybind
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("keybind silent: the flow SUCCEEDS through the direct mirror",
                r != null && r.success);
        check("keybind silent: exactly ONE command reached the server",
                game.serverReceived.size() == 1
                        && "/repair hand".equals(game.serverReceived.get(0)));
        check("keybind silent: the C01 went out through the direct-mirror fallback",
                hasEvent(game, "C01 ChatMessage \"/repair hand\" (direct-mirror fallback)"));
        check("keybind silent: the macro key press WAS posted through the exe",
                anyStartsWith(link.sent, "key 0x9"));
        check("keybind silent: helmet repaired and equipped",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 0);
        check("keybind silent: staging slot empty again", game.slots[44] == null);
        checkSafety(game, 5, "keybind silent");
        checkUntouched(game, "keybind silent");

        // the double-send race: a straggler keybind tick after the fallback
        // sent (the press finally landing, or the player tapping the key)
        // must be consumed by the drain without sending again
        game.eatMacroKeyEvents = false;
        game.lwjglEvent(game.macroKey, true, (char) 0, false);
        game.applyDeferredKeybinds();
        check("keybind silent: a straggler press after the fallback does NOT double-send",
                game.serverReceived.size() == 1);
        game.shutdown();
    }

    /**
     * The fallback refused too (a screen opened at send time, or the
     * client thread is gone): the OLD contract survives - clean abort,
     * rollback, NOTHING sent - and the abort message now carries the
     * drain's stage diagnostics instead of a bare "no send recorded".
     */
    private static void scenarioMacroFallbackRefused() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        game.eatMacroKeyEvents = true;    // the posted press never ticks
        game.refuseDirectSend = true;     // the fallback is refused too
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("fallback refused: flow failed", r != null && !r.success);
        check("fallback refused: the abort names the failed send AND the stage diagnostics",
                r != null && r.failReason != null
                        && r.failReason.contains("did not send")
                        && r.failReason.contains("nothing was confirmed")
                        && r.failReason.contains("macro diagnostics"));
        check("fallback refused: NOTHING reached the server",
                game.serverReceived.isEmpty());
        check("fallback refused: the macro key press WAS attempted through the exe",
                anyStartsWith(link.sent, "key 0x9"));
        check("fallback refused: HOLDING - the piece stays in the staging slot",
                game.slots[44] != null && game.slots[44].id == SimGame.HELMET
                        && game.slots[44].damage == 200);
        check("fallback refused: the armor slot is EMPTY (no re-wear)",
                game.slots[5] == null);
        check("fallback refused: the held slot STAYS on the staging slot",
                game.currentItem == 8);
        check("fallback refused: heldOnFailure carried",
                r != null && r.heldOnFailure);
        checkSafety(game, 5, "fallback refused");
        checkUntouched(game, "fallback refused");
        game.shutdown();
    }

    /**
     * THE LIVE 4.2.0-17 HOVER REFUSALS: the helper answered "ERR MOVE
     * <target> <parked cursor>" ("ERR MOVE 936 457 960 591") when the
     * readback caught the cursor before the injected move was applied or
     * while the player's own hand was moving it - and one refusal killed
     * the flow (two live CATASTROPHICs were rollbacks hitting a refusal).
     * The flow must re-aim and retry: the first refusals are absorbed and
     * the repair completes exactly as a clean run would.
     */
    private static void scenarioHoverRefusalTransient() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        link.failFirstHovers = 2;   // the first two hovers refuse, live-text shape
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("hover refusal: the flow SUCCEEDS (transient refusals retried)",
                r != null && r.success);
        check("hover refusal: exactly ONE command reached the server",
                game.serverReceived.size() == 1
                        && "/repair hand".equals(game.serverReceived.get(0)));
        check("hover refusal: helmet repaired and equipped",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 0);
        check("hover refusal: staging slot empty again", game.slots[44] == null);
        checkSafety(game, 5, "hover refusal");
        checkUntouched(game, "hover refusal");
        game.shutdown();
    }

    private static void scenarioHelperDiesMidFlow() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        // die right after the unequip digit: armor is in the hotbar, the
        // screen is still open - the worst moment to lose the helper
        link.failAfterCommands = 5;
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("helper death: flow failed", r != null && !r.success);
        check("helper death: armor re-equipped through the restarted helper",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 200);
        check("helper death: no command was sent", game.serverReceived.isEmpty());
        check("helper death: held slot restored", game.currentItem == 0);
        check("helper death: rolled back cleanly",
                r != null && r.note != null && r.note.contains("rolled back"));
        check("helper death: screen closed at the end",
                game.screenKind() == GamePort.SCREEN_NONE);
        checkSafety(game, 5, "helper death");
        checkUntouched(game, "helper death");
        game.shutdown();
    }

    private static void scenarioPlayerDiesMidFlow() throws Exception {
        final SimGame game = new SimGame();
        game.standardBody();
        game.serverMode = SimGame.ServerMode.SILENT;   // keeps the flow in phase C
        final SimLink link = new SimLink(game);
        Thread killer = new Thread(new Runnable() {
            public void run() {
                try {
                    Thread.sleep(300);        // armor is off, flow waits for the reply
                } catch (InterruptedException ignored) {
                }
                game.playerAlive = false;
            }
        });
        killer.start();
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(20), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        killer.join();
        RepairBrain.NativeResult r = cap.result;

        check("player death: flow failed", r != null && !r.success);
        check("player death: catastrophic note demands manual action",
                r != null && r.note != null && r.note.startsWith("MANUAL ACTION NEEDED"));
        check("player death: the armor is still in the staging hotbar slot "
                + "(documented behavior - a dead player cannot swap)",
                game.slots[44] != null && game.slots[44].id == SimGame.HELMET);
        game.shutdown();
    }

    /**
     * THE INVARIABLE RULE, at press time: a pickup can fill the staging slot
     * between the flow's snapshot and the digit press (the player is walking
     * over drops while the flow runs). Vanilla mode-2 with a non-empty
     * staging slot relocates the displaced item - the sword jump. The flow
     * must hard-abort with NOTHING pressed and NOTHING displaced.
     */
    private static void scenarioStagingOccupiedAtPress() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        // a pickup lands in the staging slot while the inventory opens for
        // the unequip - before any digit was pressed
        final int[] opens = {0};
        game.onInventoryOpen = new Runnable() {
            public void run() {
                if (++opens[0] == 1) game.slots[44] = new SimGame.Stack(777, 1, 0, 0);
            }
        };
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("staging occupied: flow failed", r != null && !r.success);
        check("staging occupied: the abort names the filled staging slot",
                r != null && r.failReason != null && r.failReason.contains("no longer empty"));
        check("staging occupied: NOTHING was pressed",
                game.digitPressesInInventory.isEmpty());
        check("staging occupied: the foreign pickup was NOT displaced",
                game.slots[44] != null && game.slots[44].id == 777);
        check("staging occupied: armor never left the body",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 200);
        check("staging occupied: no command was sent", game.serverReceived.isEmpty());
        check("staging occupied: no item was ever relocated",
                !hasEvent(game, "relocated"));
        check("staging occupied: the failed flow still closed its screen",
                game.screenKind() == GamePort.SCREEN_NONE);
        checkUntouched(game, "staging occupied");
        game.shutdown();
    }

    /**
     * Same rule for the restore direction: the armor slot must still be
     * EMPTY when the restore digit is pressed, or the press would displace
     * whatever appeared there. The flow must not press, must not displace
     * the foreign item, and must end with an explicit manual-action note
     * (the armor stays in the staging slot - the safe place it already is).
     */
    private static void scenarioRestoreSlotOccupied() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        // the armor slot is filled again right before the restore opens its
        // inventory (and stays filled for the rollback attempt as well)
        final int[] opens = {0};
        game.onInventoryOpen = new Runnable() {
            public void run() {
                if (++opens[0] >= 2) game.slots[5] = new SimGame.Stack(777, 1, 0, 0);
            }
        };
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("restore occupied: flow failed", r != null && !r.success);
        check("restore occupied: MANUAL ACTION NEEDED note",
                r != null && r.note != null && r.note.startsWith("MANUAL ACTION NEEDED"));
        check("restore occupied: exactly ONE digit pressed (the unequip only)",
                game.digitPressesInInventory.size() == 1);
        check("restore occupied: the foreign item was NOT displaced",
                game.slots[5] != null && game.slots[5].id == 777);
        check("restore occupied: the armor stayed in the staging slot",
                game.slots[44] != null && game.slots[44].id == SimGame.HELMET);
        check("restore occupied: no item was ever relocated",
                !hasEvent(game, "relocated"));
        check("restore occupied: the repair itself reached the server",
                game.serverReceived.contains("/repair hand"));
        game.shutdown();
    }

    /**
     * v4.3.0 reserveHotbar - THE FEATURE, end to end: the reserved hotbar
     * slot 9 HOLDS an item, the flow still repairs the helmet through it.
     * Vanilla mode-2 relocates the displaced item to the first free main
     * inventory slot (hotbar scanned first - all hotbar slots are occupied,
     * so container slot 18 gets it); the repaired helmet comes back and the
     * reserved slot ends EMPTY. Nothing else moves.
     */
    private static void scenarioReservedSlotHappy() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.slots[44] = new SimGame.Stack(777, 1, 0, 0);   // junk in reserved slot 9
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brainReserved(160, 9), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("reserved happy: flow succeeded", r != null && r.success);
        check("reserved happy: helmet repaired and back on the body",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 0);
        check("reserved happy: the reserved slot 9 is EMPTY again (pure end state)",
                game.slots[44] == null);
        check("reserved happy: the displaced item relocated to the first free"
                        + " main inventory slot (container slot 18)",
                game.slots[18] != null && game.slots[18].id == 777);
        check("reserved happy: exactly ONE relocation happened",
                countEventsContaining(game, "relocated") == 1);
        check("reserved happy: repair command reached the server",
                game.serverReceived.contains("/repair hand"));
        check("reserved happy: heal potion selected at the end", game.currentItem == 1);
        checkSafetyRelocationAware(game, 5, 1, "reserved happy");
        checkUntouched(game, "reserved happy");
        game.shutdown();
    }

    /**
     * The reserveHotbar guard: an OCCUPIED reserved slot with a COMPLETELY
     * full inventory has nowhere to relocate the displaced item - vanilla
     * would silently refuse the swap. The flow must refuse cleanly BEFORE
     * pressing anything.
     */
    private static void scenarioReservedSlotNoRoom() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.slots[44] = new SimGame.Stack(777, 1, 0, 0);   // junk in reserved slot 9
        for (int i = 18; i < 36; i++) game.slots[i] = new SimGame.Stack(300 + i, 1, 0, 0);
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brainReserved(160, 9), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("no room: flow failed", r != null && !r.success);
        check("no room: the abort names the missing relocation target",
                r != null && r.failReason != null && r.failReason.contains("nowhere to go"));
        check("no room: NOTHING was pressed", game.digitPressesInInventory.isEmpty());
        check("no room: no item was ever relocated",
                !hasEventContaining(game, "relocated"));
        check("no room: the junk stayed in the reserved slot",
                game.slots[44] != null && game.slots[44].id == 777);
        check("no room: armor never left the body",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 200);
        check("no room: no command was sent", game.serverReceived.isEmpty());
        check("no room: the failed flow still closed its screen",
                game.screenKind() == GamePort.SCREEN_NONE);
        game.shutdown();
    }

    /**
     * The reserved slot with a REFUSING server: the swap never applies, the
     * reserved slot still holds its previous item, and the abort must say
     * exactly that (not the pre-4.3.0 "hotbar slot is empty" diagnosis,
     * which is impossible in the reserved mode).
     */
    private static void scenarioReservedSlotRefusedSwap() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.slots[44] = new SimGame.Stack(777, 1, 0, 0);
        game.serverMode = SimGame.ServerMode.SWAP_REFUSED;
        SimLink link = new SimLink(game);
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brainReserved(160, 9), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("refused swap: flow failed", r != null && !r.success);
        check("refused swap: the abort names the unchanged reserved slot",
                r != null && r.failReason != null && r.failReason.contains("did not apply"));
        check("refused swap: the digit WAS pressed (verified hover)",
                !game.digitPressesInInventory.isEmpty());
        check("refused swap: the reserved slot kept its item",
                game.slots[44] != null && game.slots[44].id == 777);
        check("refused swap: armor still on the body",
                game.slots[5] != null && game.slots[5].damage == 200);
        check("refused swap: no relocation happened",
                !hasEventContaining(game, "relocated"));
        check("refused swap: no command was sent", game.serverReceived.isEmpty());
        check("refused swap: the failed flow still closed its screen",
                game.screenKind() == GamePort.SCREEN_NONE);
        game.shutdown();
    }

    /**
     * The reply queue can carry lines that arrived while the flow was still
     * swapping (teammates, broadcasts). A success-looking line that arrives
     * BEFORE the command was sent must never confirm a repair: the queue is
     * cleared right before Enter. Proven against a SILENT server - the flow
     * must time out and roll back, not report a success that never happened.
     */
    private static void scenarioUnrelatedSuccessLine() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.serverMode = SimGame.ServerMode.SILENT;
        SimLink link = new SimLink(game);
        // a teammate's success-looking line lands in the queue while the
        // flow is still swapping (long before the command exists)
        final int[] opens = {0};
        game.onInventoryOpen = new Runnable() {
            public void run() {
                if (++opens[0] == 1) NativeFlow.REPLY_QUEUE.add(
                        "Your item in hand has been repaired.");
            }
        };
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(20), game, link, 0, 8, 0,   // 1 s timeout
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("unrelated line: flow FAILED (no false success)", r != null && !r.success);
        check("unrelated line: the failure is the timeout, not the success path",
                r != null && r.failReason != null && r.failReason.contains("no server reply"));
        check("unrelated line: HOLDING the damaged piece (no re-wear)",
                game.slots[44] != null && game.slots[44].id == SimGame.HELMET
                        && game.slots[44].damage == 200);
        check("unrelated line: the armor slot is EMPTY", game.slots[5] == null);
        check("unrelated line: the held slot STAYS on the staging slot",
                game.currentItem == 8);
        check("unrelated line: the command was sent exactly ONCE (no duplicate retries)",
                game.serverReceived.size() == 1 && "/repair hand".equals(game.serverReceived.get(0)));
        checkSafety(game, 5, "unrelated line");
        checkUntouched(game, "unrelated line");
        game.shutdown();
    }

    /**
     * THE SOURCE-LEVEL PostMessageW/TranslateMessage VERDICT, pinned as
     * assertions over the modeled OS/LWJGL layer (WinPump: the thread
     * message queue, the PeekMessage/TranslateMessage/DispatchMessage pump,
     * WindowsKeyboard's retained-event merge and per-VK dedup):
     *
     *   - the T that opens the chat arrives as ONE COMBINED event (keycode
     *     20 AND char 't'): TranslateMessage synthesizes the WM_CHAR for the
     *     posted WM_KEYDOWN, the pump dispatches it right after, and the
     *     retained-event merge absorbs it into the key event - so the 't'
     *     can never type into the freshly opened chat field (the event was
     *     consumed in-game, before the screen existed);
     *   - typed text (MCHAR = WM_CHAR only) lands as standalone keycode-0
     *     events and types EXACTLY ONCE - there is no WM_KEYDOWN for
     *     TranslateMessage to double;
     *   - a repeated WM_KEYDOWN for a VK already down is dropped by the
     *     per-VK dedup, while its synthesized repeat WM_CHAR lands
     *     standalone (auto-repeat typing, no second key event);
     *   - the REJECTED design (WM_KEYDOWN + WM_CHAR per typed character,
     *     see WinPump.postKeyedCharRun) demonstrably DOUBLES every
     *     character: the synthesized char rides the merged key event (typed
     *     through GuiTextField's default case) while the explicit char
     *     lands as its own event (typed through keyTyped(char, 0)).
     */
    private static void scenarioPumpSemantics() {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        WinPump pump = link.pump;
        MacroSend.clearSuppression();   // this scenario tests the DRAIN path;
                                        // earlier scenarios' fallback windows
                                        // must not leak into it
        // T opens the chat through runTick's post-batch keybind poll; the
        // merged key event (key 20, char 't') was consumed in-game
        pump.postKey(0x54);
        check("pump: T opened the chat (keybind poll)",
                game.screenKind() == GamePort.SCREEN_CHAT);
        check("pump: T is ONE COMBINED event (key=20 down=1 char=116)",
                countRawEvents(link, "key=20 down=1") == 1
                        && hasRawEvent(link, "key=20 down=1 char=116"));
        check("pump: no standalone 't' char event was ever delivered",
                !hasRawEvent(link, "key=0 down=1 char=116"));
        check("pump: the 't' never typed into the field",
                "".equals(game.chatFieldText()));

        // MCHAR text: pure WM_CHAR, each char exactly once
        pump.postCharRun("/help");
        check("pump: MCHAR text typed exactly once",
                "/help".equals(game.chatFieldText()));

        // the rejected design doubles every character at the pump level
        pump.postKeyedCharRun("ab");
        check("pump: the rejected keyed-char design DOUBLES every character",
                "/helpaabb".equals(game.chatFieldText()));

        // ESC closes as one combined event, nothing sent
        pump.postKey(0x1B);
        check("pump: ESC closed the chat, nothing sent",
                game.screenKind() == GamePort.SCREEN_NONE
                        && game.serverReceived.isEmpty());

        // E opens the inventory; holding it with auto-repeat firing: the
        // per-VK dedup drops every repeated key event, but each repeat's
        // synthesized WM_CHAR lands standalone - and types NOWHERE because
        // the inventory has no text field
        pump.postHeldKey(0x45, 2);
        check("pump: E opened the inventory",
                game.screenKind() == GamePort.SCREEN_INVENTORY);
        check("pump: auto-repeat dropped by the dedup - exactly ONE E key event",
                countRawEvents(link, "key=18 down=1") == 1);
        check("pump: the repeats' synthesized chars landed standalone",
                hasRawEvent(link, "key=0 down=1 char=101"));
        check("pump: the repeat chars typed nothing (no text field in GuiContainer)",
                game.screenKind() == GamePort.SCREEN_INVENTORY);

        // ---- v4.2.0: the MACRO key (TAB) - the same merge semantics, and
        // the same keybind polling the chat opens through, now sends the
        // command directly through the handler's client-tick drain
        pump.postKey(0x1B);   // ESC closes the inventory (GuiContainer.keyTyped)
        check("pump: ESC closed the inventory",
                game.screenKind() == GamePort.SCREEN_NONE);
        int openChats = countEvents(game, "open chat");   // only the T test above
        pump.postKey(0x09);   // VK_TAB - the macro key
        check("pump: TAB arrived as ONE merged event (key=15 down=1 char=9)",
                countRawEvents(link, "key=15 down=1") == 1
                        && hasRawEvent(link, "key=15 down=1 char=9"));
        check("pump: the TAB press sent the command through the drain (one C01)",
                game.serverReceived.size() == 1
                        && "/repair hand".equals(game.serverReceived.get(0))
                        && hasEvent(game, "MACRO send \"/repair hand\""));
        check("pump: no chat screen was ever opened by the macro press",
                game.screenKind() == GamePort.SCREEN_NONE
                        && countEvents(game, "open chat") == openChats);
        check("pump: the drain recorded the send for the flow's verification",
                MacroSend.arrivedAfter(0, "/repair hand"));
        pump.postKey(0x09);   // a second press is a second command - vanilla
                              // keybind semantics (like typing it twice)
        check("pump: one press = one send (per-press drain semantics)",
                game.serverReceived.size() == 2);
        game.shutdown();
    }

    /**
     * THE v4.2.0 EXACT-STRING GUARD, end to end: the handler's drain sends
     * a DIFFERENT command than the flow expects (a mid-flow config reload
     * is the only way this can happen in production) - the MacroSend
     * verification must refuse to confirm the foreign send, the flow must
     * abort UNCONFIRMED and roll back. The wrong command itself still
     * reaches the server (a sent packet cannot be unsent) - the safety
     * property is that the flow never reports a success it did not verify.
     */
    private static void scenarioMacroWrongCommand() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        game.macroSendOverride = "/repair all";   // a reload swapped cfg.command
        Capture cap = new Capture();
        NativeFlow flow = new NativeFlow(brain(160), game, link, 0, 8, 0,
                game.armorView(0), cap, false);
        flow.run();
        RepairBrain.NativeResult r = cap.result;

        check("wrong command: flow failed", r != null && !r.success);
        check("wrong command: the abort names the recorded foreign send",
                r != null && r.failReason != null
                        && r.failReason.contains("did not send")
                        && r.failReason.contains("/repair all"));
        check("wrong command: the foreign command went out but was NEVER confirmed",
                game.serverReceived.size() == 1
                        && "/repair all".equals(game.serverReceived.get(0)));
        check("wrong command: no /repair hand was ever sent by this flow",
                !game.serverReceived.contains("/repair hand"));
        check("wrong command: HOLDING - the piece stays in the staging slot",
                game.slots[44] != null && game.slots[44].id == SimGame.HELMET
                        && game.slots[44].damage == 200);
        check("wrong command: the armor slot is EMPTY (no re-wear)",
                game.slots[5] == null);
        check("wrong command: the held slot STAYS on the staging slot",
                game.currentItem == 8);
        check("wrong command: heldOnFailure carried",
                r != null && r.heldOnFailure);
        checkSafety(game, 5, "wrong command");
        checkUntouched(game, "wrong command");
        game.shutdown();
    }

    /**
     * THE v4.2.0 MACRO KEYBIND, end to end (the feature the user asked
     * for): a real press of the macro key - the player's own or the exe
     * flow's - sends the configured command exactly once, with no chat
     * screen ever opened. Pinned: the merged TAB event, the C01 built by
     * the chat-Enter mirror, the MacroSend marker, and the vanilla gating
     * (a press while a screen is up is swallowed, never queued).
     */
    private static void scenarioMacroKeybind() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        SimLink link = new SimLink(game);
        WinPump pump = link.pump;
        MacroSend.clearSuppression();   // this scenario tests the DRAIN path;
                                        // earlier scenarios' fallback windows
                                        // must not leak into it
        // in-game (no screen): the press ticks the keybind and the drain sends
        pump.postKey(0x09);
        check("macro: one TAB press sends /repair hand exactly once",
                game.serverReceived.size() == 1
                        && "/repair hand".equals(game.serverReceived.get(0)));
        check("macro: the C01 event carries the exact command",
                hasEvent(game, "C01 ChatMessage \"/repair hand\""));
        check("macro: the marker recorded it (the flow's verification surface)",
                MacroSend.arrivedAfter(0, "/repair hand"));
        check("macro: no chat screen involved", !hasEvent(game, "open chat"));

        // vanilla gating: a press while a screen is open is swallowed -
        // the keybind is only ticked when currentScreen is null
        pump.postKey(0x54);   // T opens the chat (player's own chat)
        pump.postKey(0x09);   // TAB while the chat is open
        check("macro: a press while a screen is open sends NOTHING",
                game.serverReceived.size() == 1);
        check("macro: the swallowed press was not queued",
                countRawEvents(link, "key=15 down=1") == 2);
        // ... and it did not type a tab into the chat field either (the
        // merged event's char 9 never passes GuiTextField's char filter)
        check("macro: the merged TAB char typed nothing into the field",
                "".equals(game.chatFieldText()));
        pump.postKey(0x1B);   // ESC closes the player's chat, nothing sent
        check("macro: chat closed, still exactly one send",
                game.screenKind() == GamePort.SCREEN_NONE
                        && game.serverReceived.size() == 1);
        game.shutdown();
    }

    /**
     * THE v4.3.0 CURSOR-ONLY DIAGNOSTIC, end to end against the simulator -
     * with the potion-effect shift ACTIVE (the live failure condition), so
     * a diagnose PASS proves the corrected pipeline lands on the REAL slot.
     * The safety contract is absolute: no digit pressed in the inventory, no
     * mode-2 swap, no C01 to the server, no hotbar change, inventory
     * untouched, cursor restored, screen closed, no guard left active.
     */
    private static void scenarioDiagnoseHover() throws Exception {
        SimGame game = new SimGame();
        game.standardBody();
        game.potionEffects = true;   // the live 4.2.0-14 condition
        SimLink link = new SimLink(game);
        final boolean[] done = new boolean[1];
        final boolean[] pass = new boolean[1];
        final List<String> summary = new ArrayList<String>();
        DiagnoseFlow flow = new DiagnoseFlow(game, link, 5, "helmet",
                new DiagnoseFlow.Listener() {
                    public void onDiagnoseFinished(boolean p, List<String> s) {
                        done[0] = true;
                        pass[0] = p;
                        summary.addAll(s);
                    }
                }, true);
        flow.run();

        check("diagnose: finished with a verdict", done[0]);
        check("diagnose: PASS - Minecraft recognizes container slot 5 as hovered",
                pass[0]);
        check("diagnose: the summary names the hovered-slot verdict",
                !summary.isEmpty() && summary.get(0).contains("slot 5"));
        check("diagnose: NO digit was ever pressed in the inventory",
                game.digitPressesInInventory.isEmpty());
        check("diagnose: no mode-2 swap ever sent",
                !hasEvent(game, "C0E click"));
        check("diagnose: no /repair hand ever sent",
                game.serverReceived.isEmpty());
        check("diagnose: the held slot never changed",
                game.currentItem == 0);
        check("diagnose: the inventory is completely untouched",
                game.slots[5] != null && game.slots[5].id == SimGame.HELMET
                        && game.slots[5].damage == 200 && game.slots[44] == null);
        check("diagnose: the player's cursor was restored",
                game.cursorX == 600 && game.cursorY == 400);
        check("diagnose: the inventory screen was closed again",
                game.screen == SimGame.SCREEN_NONE);
        check("diagnose: no input guard left active",
                !InputGuard.isActive());
        checkUntouched(game, "diagnose");
        game.shutdown();
    }

    /** Brain-level gating (the pure state machine that starts every flow). */
    private static void scenarioBrainGating() {
        // piece selection: helmet (33% left) must be picked over chest (80%),
        // legs (89%), boots (100% - must never be touched); staging slot = 8
        final List<int[]> started = new ArrayList<int[]>();
        RepairBrain brain = brain(160);
        RepairBrain.Snapshot s = snapshot(standardHotbar(), true);
        RecordingOutput out = new RecordingOutput(started);
        String reason = brain.requestManualRepair(s, out, false);
        check("gating: flow started", reason == null && !started.isEmpty());
        check("gating: most damaged piece picked (helmet, index 0)",
                !started.isEmpty() && started.get(0)[0] == 0);
        check("gating: the EMPTY hotbar slot used as staging",
                !started.isEmpty() && started.get(0)[1] == 8);

        // full hotbar: clean refusal BEFORE anything is clicked
        started.clear();
        RepairBrain brain2 = brain(160);
        RepairBrain.Snapshot full = snapshot(standardHotbarFull(), true);
        String reason2 = brain2.requestManualRepair(full, new RecordingOutput(started), false);
        check("gating: full hotbar refused with the clean reason",
                "no empty hotbar slot".equals(reason2) && started.isEmpty());

        // everything at 100%: nothing to repair
        RepairBrain.ItemView[] perfect = new RepairBrain.ItemView[9];
        for (int i = 0; i < 9; i++) perfect[i] = emptyView();
        RepairBrain.Snapshot perfectSnap = snapshot(perfect, false);
        String reason3 = brain(160).requestManualRepair(perfectSnap,
                new RecordingOutput(started), false);
        check("gating: perfect armor -> nothing to repair",
                "nothing to repair".equals(reason3));

        // ---- v4.3.0 reserveHotbar gating --------------------------------
        // reserved slot 9 with an OCCUPIED slot: the flow starts with the
        // reserved slot as staging (this is the feature - no empty slot
        // needed), provided one other inventory slot is free
        started.clear();
        RepairBrain brainRes = brainReserved(160, 9);
        RepairBrain.ItemView[] resHotbar = standardHotbarFull();
        RepairBrain.Snapshot resSnap = snapshot(resHotbar, true);
        String reasonRes = brainRes.requestManualRepair(resSnap,
                new RecordingOutput(started), false);
        check("reserve: occupied reserved slot starts the flow",
                reasonRes == null && !started.isEmpty());
        check("reserve: the RESERVED hotbar slot 9 used as staging",
                !started.isEmpty() && started.get(0)[1] == 8);

        // reserved slot 9 occupied + completely full inventory: clean refusal
        // BEFORE anything happens (the displaced item has nowhere to go)
        started.clear();
        RepairBrain.ItemView[] mainFull = new RepairBrain.ItemView[27];
        for (int i = 0; i < 27; i++) mainFull[i] = new RepairBrain.ItemView(400 + i, 1, 0, 0);
        RepairBrain.Snapshot noRoom = snapshotWithMain(standardHotbarFull(), mainFull, true);
        String reasonNoRoom = brainReserved(160, 9).requestManualRepair(noRoom,
                new RecordingOutput(started), false);
        check("reserve: full inventory refused with the clean reason",
                "reserved slot no room".equals(reasonNoRoom) && started.isEmpty());

        // reserved slot 9 EMPTY: pure two-way swap, starts fine even with a
        // full hotbar
        started.clear();
        RepairBrain.ItemView[] resEmpty = standardHotbarFull();
        resEmpty[8] = emptyView();
        String reasonResEmpty = brainReserved(160, 9).requestManualRepair(
                snapshot(resEmpty, true), new RecordingOutput(started), false);
        check("reserve: empty reserved slot starts the flow",
                reasonResEmpty == null && !started.isEmpty());

        // reserved slot 9 occupied, one free MAIN slot: starts (relocation target)
        started.clear();
        RepairBrain.ItemView[] mainOneFree = new RepairBrain.ItemView[27];
        for (int i = 0; i < 27; i++) mainOneFree[i] = new RepairBrain.ItemView(400 + i, 1, 0, 0);
        mainOneFree[26] = emptyView();
        String reasonResTarget = brainReserved(160, 9).requestManualRepair(
                snapshotWithMain(standardHotbarFull(), mainOneFree, true),
                new RecordingOutput(started), false);
        check("reserve: one free main slot is a relocation target",
                reasonResTarget == null && !started.isEmpty());
    }

    /** snapshot() with a custom main inventory (27 entries, 0..26). */
    private static RepairBrain.Snapshot snapshotWithMain(RepairBrain.ItemView[] hotbar,
                                                         RepairBrain.ItemView[] main,
                                                         boolean damagedArmor) {
        RepairBrain.Snapshot base = snapshot(hotbar, damagedArmor);
        return new RepairBrain.Snapshot(base.playerActive, base.canClick, base.invScreenOpen,
                base.selectedHotbar, hotbar, main, base.armor, base.replies,
                base.screenClear, base.nativeAvailable, base.hotbarKeyUsable,
                base.healPotionSlot);
    }

    // ------------------------------------------------------------- plumbing

    /** Output that records startNativeFlow calls (the brain's exe handoff). */
    private static final class RecordingOutput implements RepairBrain.Output {
        private final List<int[]> started;

        RecordingOutput(List<int[]> started) {
            this.started = started;
        }

        public boolean startNativeFlow(int armorIndex, int hotbarE, RepairBrain.Snapshot s) {
            started.add(new int[]{armorIndex, hotbarE});
            return true;
        }

        public void cancelNativeFlow() {
        }

        public void chatLine(String kind, String message) {
        }

        public void clickSwap(int containerSlot, int hotbarIndex) {
        }

        public void setHeld(int hotbarIndex) {
        }

        public void sendChat(String message) {
        }

        public void openInventory() {
        }

        public void closeInventory() {
        }

        public void log(String level, String message) {
        }

        public void testLine(String kind, String message) {
        }
    }

    /**
     * Drives the REAL RepairBrain packet-mode state machine against the
     * SimGame inventory: clickSwap applies the vanilla mode-2 swap
     * (SimGame.swapMode2, transcribed 1:1 from the decompiled source),
     * setHeld changes the selection, sendChat reaches the fake server.
     * The chat lines (kind + text) are recorded for the hold assertions.
     */
    private static final class PacketDriver implements RepairBrain.Output {
        final SimGame game;
        final List<String> chat = new ArrayList<String>();
        int swaps = 0;

        PacketDriver(SimGame game) {
            this.game = game;
        }

        public void clickSwap(int containerSlot, int hotbarIndex) {
            swaps++;
            game.swapMode2(containerSlot, hotbarIndex);
            game.events.add("packet C0E click window=0 slot=" + containerSlot
                    + " button=" + hotbarIndex + " mode=2");
        }

        public void setHeld(int hotbarIndex) {
            game.currentItem = hotbarIndex;
        }

        public void sendChat(String message) {
            game.serverReceived.add(message);
            game.serverHandle(message);
        }

        public void openInventory() {
            game.screen = GamePort.SCREEN_INVENTORY;
        }

        public void closeInventory() {
            game.screen = GamePort.SCREEN_NONE;
        }

        public boolean startNativeFlow(int armorIndex, int hotbarE, RepairBrain.Snapshot s) {
            return false; // packet mode never hands off to the exe
        }

        public void cancelNativeFlow() {
        }

        public void chatLine(String kind, String message) {
            chat.add(kind + ": " + message);
        }

        public void log(String level, String message) {
        }

        public void testLine(String kind, String message) {
            chat.add("test/" + kind + ": " + message);
        }
    }

    /** True when the driver recorded a chatLine of `kind` containing `needle`. */
    private static boolean hasChatLine(PacketDriver out, String kind, String needle) {
        for (String line : out.chat) {
            if (line.startsWith(kind + ": ") && line.contains(needle)) return true;
        }
        return false;
    }

    /** A Snapshot view of the SimGame state (server-synced, like McPort). */
    private static RepairBrain.Snapshot simSnapshot(SimGame game) {
        RepairBrain.ItemView[] hotbar = new RepairBrain.ItemView[9];
        for (int i = 0; i < 9; i++) hotbar[i] = game.hotbarView(i);
        RepairBrain.ItemView[] main = new RepairBrain.ItemView[27];
        for (int i = 0; i < 27; i++) {
            SimGame.Stack s = game.slots[9 + i];
            main[i] = s == null ? new RepairBrain.ItemView(-1, 0, 0, 0) : s.view();
        }
        RepairBrain.ItemView[] armor = new RepairBrain.ItemView[4];
        for (int i = 0; i < 4; i++) armor[3 - i] = game.armorView(i); // 0=helmet..3=boots
        List<String> replies = new ArrayList<String>();
        String raw;
        while ((raw = NativeFlow.REPLY_QUEUE.poll()) != null) {
            replies.add(raw);
        }
        boolean[] keyUsable = new boolean[9];
        for (int i = 0; i < 9; i++) keyUsable[i] = true;
        int heal = -1;
        for (int i = 0; i < 9; i++) {
            if (game.slots[36 + i] != null && game.slots[36 + i].id == SimGame.POTION) {
                heal = i;
                break;
            }
        }
        int kind = game.screenKind();
        return new RepairBrain.Snapshot(game.playerActive(),
                kind != GamePort.SCREEN_OTHER && kind != GamePort.SCREEN_CHAT,
                kind == GamePort.SCREEN_INVENTORY,
                game.heldSlot(), hotbar, main, armor,
                replies.toArray(new String[replies.size()]),
                kind == GamePort.SCREEN_NONE, false, keyUsable, heal);
    }

    /** Ticks the brain until the flow ends (bounded - failures must end too). */
    private static void runPacketFlow(RepairBrain brain, SimGame game, PacketDriver out)
            throws Exception {
        for (int t = 0; t < 400 && brain.isBusy(); t++) {
            brain.tick(simSnapshot(game), out);
            Thread.sleep(10);   // the fake server replies after ~40 ms real time
        }
    }

    /** Standard settings (humanize OFF for deterministic timing). */
    private static RepairBrain brain(int repairTimeoutTicks) {
        return brainWithSuccessPattern(repairTimeoutTicks,
                "(?i)(your item in hand has been repaired|has been repaired|repaired your)");
    }

    /**
     * A brain with /armorrepair test ARMED (brain.isTestRunning() = true):
     * beginTest starts the flow machinery (exe handoff recorded by a
     * RecordingOutput, brain parked in S_NATIVE) so a NativeFlow built on
     * this brain takes the test-mode paths - the rollback-on-verdict
     * contract, no hold.
     */
    private static RepairBrain brainTest(int repairTimeoutTicks) {
        RepairBrain b = brain(repairTimeoutTicks);
        String err = b.beginTest(snapshot(standardHotbar(), true),
                new RecordingOutput(new ArrayList<int[]>()));
        check("brainTest: the test flow armed", err == null);
        return b;
    }

    /** Packet-mode brain (exeMode OFF) with the reserved slot enabled. */
    private static RepairBrain brainReservedPacket(int repairTimeoutTicks, int reserveSlot) {
        return new RepairBrain(new RepairBrain.Settings(
                true, "/repair hand",
                "(?i)(your item in hand has been repaired|has been repaired|repaired your)",
                standardFailurePatterns(),
                repairTimeoutTicks, 20, 4, 1, 1,
                false, // humanize OFF - deterministic
                true,  // guiAssist
                false, // exeMode OFF - the packet path
                true, reserveSlot));
    }

    /** Standard settings with the v4.3.0 reserveHotbar slot enabled. */
    private static RepairBrain brainReserved(int repairTimeoutTicks, int reserveSlot) {
        return new RepairBrain(new RepairBrain.Settings(
                true, "/repair hand",
                "(?i)(your item in hand has been repaired|has been repaired|repaired your)",
                standardFailurePatterns(),
                repairTimeoutTicks, 20, 4, 1, 1,
                false, // humanize OFF - deterministic
                true, true, true, reserveSlot));
    }

    /** The default failurePatterns list, shared by the settings builders. */
    private static String[] standardFailurePatterns() {
        return new String[]{
                "do not have permission", "don't have permission",
                "no permission", "not permitted", "command.notpermitted",
                "permission denied", "insufficient permission",
                "unknown command", "invalid command", "unknown or incomplete command",
                "must be holding", "must hold", "nothing to repair",
                "cannot repair", "can't repair", "cannot afford", "not enough"};
    }

    private static RepairBrain brainWithSuccessPattern(int repairTimeoutTicks, String pattern) {
        return new RepairBrain(new RepairBrain.Settings(
                true, "/repair hand", pattern,
                standardFailurePatterns(),
                repairTimeoutTicks, 20, 4, 1, 1,
                false, // humanize OFF - deterministic
                true, true, true));
    }

    private static RepairBrain.ItemView emptyView() {
        return new RepairBrain.ItemView(-1, 0, 0, 0);
    }

    private static RepairBrain.ItemView[] standardHotbar() {
        RepairBrain.ItemView[] hotbar = new RepairBrain.ItemView[9];
        for (int i = 0; i < 9; i++) hotbar[i] = new RepairBrain.ItemView(50 + i, 3, 0, 0);
        hotbar[0] = new RepairBrain.ItemView(99, 1, 0, 1000);   // sword (held)
        hotbar[1] = new RepairBrain.ItemView(SimGame.POTION, 1, 0, 0);
        hotbar[8] = emptyView();                                 // ONE empty slot
        return hotbar;
    }

    private static RepairBrain.ItemView[] standardHotbarFull() {
        RepairBrain.ItemView[] hotbar = new RepairBrain.ItemView[9];
        for (int i = 0; i < 9; i++) hotbar[i] = new RepairBrain.ItemView(50 + i, 3, 0, 0);
        return hotbar;
    }

    private static RepairBrain.Snapshot snapshot(RepairBrain.ItemView[] hotbar,
                                                 boolean damagedArmor) {
        RepairBrain.ItemView[] main = new RepairBrain.ItemView[27];
        for (int i = 0; i < 27; i++) main[i] = emptyView();
        // Snapshot armor array is BOOTS-first: armor[0]=boots .. armor[3]=helmet
        RepairBrain.ItemView[] armor = new RepairBrain.ItemView[4];
        armor[3] = damagedArmor ? new RepairBrain.ItemView(SimGame.HELMET, 1, 200, 300)
                : new RepairBrain.ItemView(SimGame.HELMET, 1, 0, 300);
        armor[2] = damagedArmor ? new RepairBrain.ItemView(SimGame.CHEST, 1, 100, 500)
                : new RepairBrain.ItemView(SimGame.CHEST, 1, 0, 500);
        armor[1] = damagedArmor ? new RepairBrain.ItemView(SimGame.LEGS, 1, 50, 450)
                : new RepairBrain.ItemView(SimGame.LEGS, 1, 0, 450);
        armor[0] = new RepairBrain.ItemView(SimGame.BOOTS, 1, 0, 400);   // 100% - never touched
        boolean[] keyUsable = new boolean[9];
        for (int i = 0; i < 9; i++) keyUsable[i] = true;
        return new RepairBrain.Snapshot(true, true, false, 0, hotbar, main, armor,
                new String[0], true, true, keyUsable, 1);
    }

    // ------------------------------------------------------------ assertions

    /**
     * THE click-safety invariant: every digit key that was pressed while the
     * inventory was open must have been pressed over the TARGET armor slot
     * (the game's own hovered-slot state said so at press time). This is the
     * property whose absence caused the 3.0.0 live inventory shuffle.
     */
    private static void checkSafety(SimGame game, int targetSlot, String tag) {
        check(tag + ": digit keys pressed with the inventory open: "
                + game.digitPressesInInventory.size(),
                !game.digitPressesInInventory.isEmpty());
        for (int[] p : game.digitPressesInInventory) {
            check(tag + ": digit press (vk 0x" + Integer.toHexString(p[0])
                    + ", hotbar " + p[2] + ") was over the TARGET slot " + targetSlot
                    + " (hovered " + p[1] + ")", p[1] == targetSlot);
        }
        // nothing else may ever have moved: no clicks exist in the protocol,
        // and no swap may touch any slot other than the armor + staging slot
        for (String e : game.events) {
            if (e.startsWith("C0E click")) {
                boolean okSlot = e.contains("slot=" + targetSlot + " ");
                check(tag + ": swap only ever targeted the armor slot (\"" + e + "\")", okSlot);
            }
            if (e.contains("relocated")) {
                check(tag + ": NO item was ever relocated (the sword jump) (\"" + e + "\")",
                        false);
            }
        }
    }

    /**
     * v4.3.0 reserveHotbar edition of the click-safety invariant: the digit
     * presses still all happen over the TARGET armor slot and every swap
     * click still targets it - but the expected number of vanilla
     * relocations (the displaced reserved-slot item) is ALLOWED and counted,
     * any surplus relocation is still a hard failure.
     */
    private static void checkSafetyRelocationAware(SimGame game, int targetSlot,
                                                   int allowedRelocations, String tag) {
        check(tag + ": digit keys pressed with the inventory open: "
                + game.digitPressesInInventory.size(),
                !game.digitPressesInInventory.isEmpty());
        for (int[] p : game.digitPressesInInventory) {
            check(tag + ": digit press (vk 0x" + Integer.toHexString(p[0])
                    + ", hotbar " + p[2] + ") was over the TARGET slot " + targetSlot
                    + " (hovered " + p[1] + ")", p[1] == targetSlot);
        }
        for (String e : game.events) {
            if (e.startsWith("C0E click")) {
                boolean okSlot = e.contains("slot=" + targetSlot + " ");
                check(tag + ": swap only ever targeted the armor slot (\"" + e + "\")", okSlot);
            }
        }
        int relocations = countEventsContaining(game, "relocated");
        check(tag + ": exactly " + allowedRelocations + " vanilla relocation(s)"
                        + " (found " + relocations + ")",
                relocations == allowedRelocations);
    }

    /** Only the armor slot, the staging slot and the held selection change. */
    private static void checkUntouched(SimGame game, String tag) {
        check(tag + ": chest untouched",
                game.slots[6] != null && game.slots[6].id == SimGame.CHEST
                        && game.slots[6].damage == 100);
        check(tag + ": leggings untouched",
                game.slots[7] != null && game.slots[7].id == SimGame.LEGS
                        && game.slots[7].damage == 50);
        check(tag + ": boots (100%) untouched",
                game.slots[8] != null && game.slots[8].id == SimGame.BOOTS
                        && game.slots[8].damage == 0);
        check(tag + ": sword still in hotbar 0",
                game.slots[36] != null && game.slots[36].id == 99);
        check(tag + ": potion still in hotbar 1",
                game.slots[37] != null && game.slots[37].id == SimGame.POTION);
        boolean junk = true;
        for (int i = 2; i < 8; i++) {
            if (game.slots[36 + i] == null || game.slots[36 + i].id != 50 + i) junk = false;
        }
        check(tag + ": junk hotbar slots 2-7 untouched", junk);
        boolean main = true;
        for (int i = 9; i < 18; i++) {
            if (game.slots[i] == null || game.slots[i].id != 200 + i) main = false;
        }
        check(tag + ": main inventory rows untouched", main);
    }

    private static boolean hasEvent(SimGame game, String prefix) {
        for (String e : game.events) {
            if (e.startsWith(prefix)) return true;
        }
        return false;
    }

    /** Contains-based event lookup (vanilla relocation log lines are indented). */
    private static boolean hasEventContaining(SimGame game, String needle) {
        for (String e : game.events) {
            if (e.contains(needle)) return true;
        }
        return false;
    }

    /** Contains-based event count (vanilla relocation log lines are indented). */
    private static int countEventsContaining(SimGame game, String needle) {
        int n = 0;
        for (String e : game.events) {
            if (e.contains(needle)) n++;
        }
        return n;
 }

    private static int countEvents(SimGame game, String prefix) {
        int n = 0;
        for (String e : game.events) {
            if (e.startsWith(prefix)) n++;
        }
        return n;
    }

    /** Any recorded link command starts with the prefix? */
    private static boolean anyStartsWith(java.util.List<String> lines, String prefix) {
        for (String e : lines) {
            if (e.startsWith(prefix)) return true;
        }
        return false;
    }

    /** Raw LWJGL event delivered by the pump ("key=20 down=1 char=116")? */
    private static boolean hasRawEvent(SimLink link, String raw) {
        return link.pump.rawEvents.contains(raw);
    }

    private static int countRawEvents(SimLink link, String prefix) {
        int n = 0;
        for (String e : link.pump.rawEvents) {
            if (e.startsWith(prefix)) n++;
        }
        return n;
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) {
            failures++;
            failureLines.add(what);
            System.out.println("  FAIL  " + what);
        } else {
            System.out.println("  ok    " + what);
        }
    }

    private HeadlessTest() {
    }
}
