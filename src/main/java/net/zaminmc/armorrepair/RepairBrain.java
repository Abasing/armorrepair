package net.zaminmc.armorrepair;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Pure, Minecraft-free state machine for the armor repair flow.
 * v4.2.2 - HOLD-ONLY FLOW: the flow moves the damaged piece into an EMPTY
 * staging hotbar slot and holds it in the player's hand. THAT IS ALL. The
 * repair command is never sent (the 4.2.1 "ghost item" failure - the
 * command never repaired the mod-held piece), nothing is swapped back and
 * no potion is selected; the player repairs the piece themselves (their
 * macro key press or chat) and re-equips it when they are done.
 *
 * THE ONE RULE THIS STATE MACHINE ENFORCES (learned from the live SkyPVP
 * failure): the armor is ONLY ever swapped with a hotbar slot that is EMPTY
 * in the server-synced view. Vanilla 1.8.9 Container.slotClick (mode 2,
 * hotbar swap) moves a non-armor item that cannot enter the armor slot -
 * e.g. the sword you are holding - to the FIRST EMPTY slot anywhere in the
 * inventory (InventoryPlayer.getFirstEmptyStack scans the hotbar first).
 * That is exactly the "my sword jumped to another slot and I was left
 * hanging" bug. Swapping armor <-> empty hotbar slot is a pure two-way
 * exchange: nothing else moves. When no hotbar slot is free the request is
 * refused with a clean reason ("no empty hotbar slot") BEFORE anything is
 * clicked - the v2.x held-item stash dance is gone for good.
 *
 * Everything the mod does is bit-for-bit what a player does:
 *   - swap  : window 0 click, mode 2 (number-key hotbar swap) via
 *             PlayerControllerMP.windowClick - identical to pressing 1-9 over
 *             a slot in the survival inventory screen.
 *   - held  : set inventory.currentItem and send C09PacketHeldItemChange -
 *             identical to pressing a hotbar key in game (the vanilla
 *             PlayerControllerMP.syncCurrentPlayItem path).
 * No GUI is opened, the cursor is never touched, no mode-0 pickups, no
 * direct inventory writes. If the server rejects/undoes a swap the flow
 * rolls back ONLY what was actually applied and cools down; it never
 * escalates to click types that could relocate items.
 *
 * v4.0.0 spam protection: presses are drained by the keybind wrapper, a
 * short cooldown (cooldownTicks) runs after every flow, and requests while
 * a flow is running are dropped silently ("busy"). /armorrepair test keeps
 * the v2.1.0 semantics: ONE narrated diagnostic flow with a PASS/FAIL
 * verdict - in v4.2.2 the PASS verdict is the hold itself.
 *
 * Container slot layout (vanilla player inventory container, window 0):
 *   0      crafting result
 *   1-4    2x2 crafting grid
 *   5-8    armor (5 = helmet, 6 = chestplate, 7 = leggings, 8 = boots)
 *   9-35   main inventory
 *   36-44  hotbar (36 = hotbar slot 0 .. 44 = hotbar slot 8)
 * Armor array convention: armor[0] = boots .. armor[3] = helmet.
 */
public final class RepairBrain {

    public static final String VERSION = "4.2.2";

    /** Container slot ids of the armor slots, indexed 0=helmet..3=boots. */
    public static final int[] ARMOR_SLOTS = {5, 6, 7, 8};
    public static final String[] PIECE_NAMES = {"helmet", "chestplate", "leggings", "boots"};

    // ------------------------------------------------------------------ data

    /** Immutable view of one item stack (id -1 / count 0 = empty). */
    public static final class ItemView {
        public final int id;
        public final int count;
        public final int damage;
        public final int maxDamage;

        public ItemView(int id, int count, int damage, int maxDamage) {
            this.id = id;
            this.count = count;
            this.damage = damage;
            this.maxDamage = maxDamage;
        }

        public boolean isPresent() {
            return id >= 0 && count > 0;
        }

        public boolean sameStack(ItemView o) {
            return o != null && id == o.id && count == o.count && damage == o.damage;
        }

        public boolean sameType(ItemView o) {
            return o != null && id == o.id;
        }

        public String toString() {
            return "Item{id=" + id + ", n=" + count + ", dmg=" + damage + "/" + maxDamage + "}";
        }
    }

    /** Snapshot of the player state for one tick. */
    public static final class Snapshot {
        /** False when the player is gone / dead; the flow resets. */
        public final boolean playerActive;
        /** True when window 0 is usable: no foreign container (chest etc.) open. */
        public final boolean canClick;
        /** True while the player's own inventory screen (GuiInventory) is open. */
        public final boolean invScreenOpen;
        /** Currently selected hotbar index (0-8). */
        public final int selectedHotbar;
        /** Hotbar contents, hotbar[0..8] == container slots 36..44. */
        public final ItemView[] hotbar;
        /** Main inventory, main[0..26] == container slots 9..35. */
        public final ItemView[] main;
        /** Armor, armor[0]=boots .. armor[3]=helmet == container slots 8..5. */
        public final ItemView[] armor;
        /** Server chat lines received since the previous tick (raw, may contain color codes). */
        public final String[] replies;
        /** v3.0.0: no screen is open at all (needed before an exe flow can press E). */
        public final boolean screenClear;
        /** v3.0.0: the external helper exe is usable (Windows + spawnable). */
        public final boolean nativeAvailable;
        /** v3.0.0: hotbar slots whose keybind is a keyboard key the exe can post (null = all). */
        public final boolean[] hotbarKeyUsable;
        /** v3.0.0: first hotbar slot with a splash potion of healing, -1 = none. */
        public final int healPotionSlot;

        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies) {
            this(playerActive, canClick, invScreenOpen, selectedHotbar, hotbar, main, armor,
                    replies, false, false, null, -1);
        }

        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies,
                        boolean screenClear, boolean nativeAvailable,
                        boolean[] hotbarKeyUsable, int healPotionSlot) {
            this.playerActive = playerActive;
            this.canClick = canClick;
            this.invScreenOpen = invScreenOpen;
            this.selectedHotbar = selectedHotbar;
            this.hotbar = hotbar;
            this.main = main;
            this.armor = armor;
            this.replies = replies == null ? new String[0] : replies;
            this.screenClear = screenClear;
            this.nativeAvailable = nativeAvailable;
            this.hotbarKeyUsable = hotbarKeyUsable;
            this.healPotionSlot = healPotionSlot;
        }

        /** View of a container slot in 5..44 (armor, main inventory + hotbar). */
        public ItemView slotView(int slot) {
            if (slot >= 5 && slot <= 8) return armor[8 - slot];
            if (slot >= 9 && slot <= 35) return main[slot - 9];
            if (slot >= 36 && slot <= 44) return hotbar[slot - 36];
            throw new IllegalArgumentException("slot " + slot);
        }
    }

    /** Actions the brain asks the host to perform - all player-like. */
    public interface Output {
        /** Send a "swap container slot with hotbar slot" click (window 0, mode 2). */
        void clickSwap(int containerSlot, int hotbarIndex);

        /** Select a hotbar slot as the held item (currentItem + C09 packet). */
        void setHeld(int hotbarIndex);

        /** Send a chat message (the repair command). */
        void sendChat(String message);

        /**
         * Open the player's own inventory screen exactly like pressing E:
         * C16PacketClientStatus(OPEN_INVENTORY_ACHIEVEMENT) + GuiInventory.
         */
        void openInventory();

        /** Close it exactly like E/Esc: C0DPacketCloseWindow(0) + screen down. */
        void closeInventory();

        /**
         * v3.0.0: launch the external-exe repair flow for one armor piece on
         * the background executor. Returns false when the helper could not
         * be started (the brain then falls back to the packet flow).
         */
        boolean startNativeFlow(int armorIndex, int hotbarE, Snapshot snapshotAtStart);

        /** v3.0.0: cancel a running native flow (world/player changed). */
        void cancelNativeFlow();

        /**
         * v3.0.0 minimal chat notification (kind "success"/"fail"/"warn").
         * This is the ONLY thing the mod prints into the chat by default;
         * everything else goes to the log/console.
         */
        void chatLine(String kind, String message);

        /** Diagnostic logging; level is "debug", "info", "warn" or "error". */
        void log(String level, String message);

        /**
         * Test-mode report line (/armorrepair test). kind is "info", "pass"
         * or "fail". The host shows these in the chat even with
         * echoToChat=false - they are the direct answer to the command.
         */
        void testLine(String kind, String message);
    }

    /** Immutable flow settings. */
    public static final class Settings {
        public final boolean enabled;
        /** Repair command sent to the server. Unused in v4.2.2 (hold-only). */
        public final String command;
        /** Regex matched (case-insensitively, find()) against every server reply. Unused in v4.2.2. */
        public final String successPattern;
        /** Substrings that mark an outright failure reply. Unused in v4.2.2. */
        public final String[] failurePatterns;
        /** How long to wait for the server's reply, in ticks. Unused in v4.2.2. */
        public final int repairTimeoutTicks;
        /** v4.0.0: cooldown after every flow before the next manual repair. */
        public final int cooldownTicks;
        /** Ticks to wait after each click before trusting the synced view. */
        public final int verifyDelayTicks;
        /** Small pause between flow steps (looks human, lets syncs land). */
        public final int stepDelayTicks;
        /** Pause after the held-item change before sending the command. */
        public final int settleTicks;
        /** Add +-2 ticks of jitter to every wait (human-like). */
        public final boolean humanize;
        /**
         * Open the real inventory screen (exactly like pressing E) while the
         * swap clicks run, and close it afterwards - the packet-for-packet
         * state a real player is in (C16 OPEN_INVENTORY on open, C0D
         * CloseWindow(0) on close). The live SkyPVP server drops window
         * clicks that arrive without it. false = invisible headless clicks.
         */
        public final boolean guiAssist;
        /**
         * v3.0.0: run the repair flow through the external ArmorRepairHelper
         * exe. The helper posts REAL window input (E key, hotbar digit keys,
         * chat typing) into the Minecraft window; the vanilla client builds
         * and sends every packet itself. false = legacy packet mode
         * (mod-side PlayerControllerMP clicks + C09/C01 packets).
         */
        public final boolean exeMode;
        /**
         * v3.0.0: after a SUCCESSFUL repair, select the first hotbar slot
         * holding a splash potion of healing instead of the previously held
         * slot (only hotbar potions count - inventory potions cannot be
         * drunk mid-fight). Falls back to the previously held slot when no
         * splash healing potion is in the hotbar.
         */
        public final boolean preferHealPotion;

        public Settings(boolean enabled, String command, String successPattern,
                        String[] failurePatterns, int repairTimeoutTicks, int cooldownTicks,
                        int verifyDelayTicks, int stepDelayTicks, int settleTicks,
                        boolean humanize, boolean guiAssist, boolean exeMode,
                        boolean preferHealPotion) {
            this.enabled = enabled;
            this.command = command;
            this.successPattern = successPattern == null ? "" : successPattern;
            this.failurePatterns = failurePatterns == null ? new String[0] : failurePatterns;
            this.repairTimeoutTicks = Math.max(20, repairTimeoutTicks);
            this.cooldownTicks = Math.max(0, cooldownTicks);
            this.verifyDelayTicks = Math.max(1, verifyDelayTicks);
            this.stepDelayTicks = Math.max(0, stepDelayTicks);
            this.settleTicks = Math.max(0, settleTicks);
            this.humanize = humanize;
            this.guiAssist = guiAssist;
            this.exeMode = exeMode;
            this.preferHealPotion = preferHealPotion;
        }
    }

    // ------------------------------------------------------------------ state

    private static final int
            S_IDLE = 0, S_MOVE = 1, S_VERIFY_MOVE = 2, S_RESTORE = 3,
            S_PAUSED = 4,
            S_NATIVE = 5; // v3.0.0: the external exe runs the flow

    private final Settings cfg;
    private final Pattern successRegex;

    /** Global tick counter, one per tick() call. */
    private long ticks = 0;
    /** Tick counter that only advances while the flow is running and unpaused. */
    private long flowTicks = 0;

    private boolean runtimeEnabled;

    // ---- v4.0.0 manual trigger queue ---------------------------------------
    /** A manual request waits for the screen to close (exe mode, chat open). */
    private boolean pendingManual;
    /** The queued request is a /armorrepair test. */
    private boolean pendingTest;
    /** Drop the queued request after this tick. */
    private long pendingDeadline;
    /** Earliest tick at which the next manual repair may start. */
    private long cooldownUntil;

    // ---- /armorrepair test (v2.1.0) --------------------------------------
    /** The currently running flow is a test flow (one piece, no counters). */
    private boolean testActive;

    private int state = S_IDLE;
    /** Sub-step index inside S_MOVE / S_VERIFY_MOVE / S_RESTORE. */
    private int step = 0;
    /** Ticks spent paused (foreign container open). */
    private int pausedTicks = 0;
    /** Earliest flowTick at which the current step may continue. */
    private long waitUntil = 0;
    private int retriesLeft = 0;
    private int reassertsLeft = 0;
    /** gui assist: the flow asked the host to open the inventory screen. */
    private boolean screenOpenByUs;
    /** gui assist: reopen attempts this flow (the player keeps pressing Esc). */
    private int screenOpenTries;

    // The active flow
    private int armorSlot = -1;          // container slot 5..8
    private int armorIndex = -1;         // 0=helmet..3=boots
    private ItemView armorSnapshot;
    private int hotbarE = -1;            // hotbar index the armor is moved to
    private int originalHeld = -1;
    private boolean armorMoved;
    private boolean heldChanged;
    private boolean rollback;
    private String failReason;
    private long flowStartedAt = -1;
    private String lastRejectHint = "";

    // ---- v3.0.0 native (exe) flow ------------------------------------------
    /** Tick at which the running native flow started (hard cap guard). */
    private long nativeStartedAt = -1;

    /** v3.0.0 outcome of an external-exe flow, produced by the NativeFlow. */
    public static final class NativeResult {
        public final boolean success;
        /** Null on success; short failure reason otherwise. */
        public final String failReason;
        /** Extra info for the chat line (e.g. the slot the piece is held in). */
        public final String note;

        public NativeResult(boolean success, String failReason, String note) {
            this.success = success;
            this.failReason = failReason;
            this.note = note;
        }
    }

    public RepairBrain(Settings settings) {
        this.cfg = settings;
        this.runtimeEnabled = settings.enabled;
        Pattern p;
        try {
            p = settings.successPattern.isEmpty() ? null : Pattern.compile(settings.successPattern);
        } catch (PatternSyntaxException e) {
            p = null;
        }
        this.successRegex = p;
    }

    // ------------------------------------------------------------- public API

    public boolean isBusy() {
        return state != S_IDLE;
    }

    public String stateName() {
        switch (state) {
            case S_IDLE: return "IDLE";
            case S_MOVE: return "MOVE(step " + step + ")";
            case S_VERIFY_MOVE: return "VERIFY_MOVE";
            case S_RESTORE: return "RESTORE(step " + step + ")";
            case S_PAUSED: return "PAUSED";
            case S_NATIVE: return "NATIVE(exe flow running)";
            default: return "?";
        }
    }

    public boolean isRuntimeEnabled() {
        return runtimeEnabled;
    }

    public void setRuntimeEnabled(boolean v) {
        runtimeEnabled = v;
    }

    /** Ticks left before the next manual repair may start (0 = ready). */
    public int getCooldownRemaining() {
        long left = cooldownUntil - ticks;
        return left > 0 ? (int) left : 0;
    }

    /** True while a /armorrepair test flow is queued or running. */
    public boolean isTestRunning() {
        return (pendingManual && pendingTest) || testActive;
    }

    /**
     * v4.0.0 manual trigger: start ONE flow on the most damaged equipped
     * piece (the keybind and /armorrepair repair both come through here).
     * Pieces at 100% durability are never touched; the piece with the
     * LOWEST remaining durability in percent is moved to the staging slot
     * first, ties fall back to the largest absolute damage. v4.2.2: the
     * flow ENDS with the piece held in the staging slot - the player
     * repairs and re-equips it manually.
     *
     * @param test true for a /armorrepair test flow (narrated, verdict)
     * @return null when the flow started or was queued behind an open
     *         screen; otherwise a short lowercase reason code - map it with
     *         {@link #reasonMessage} / {@link #reasonKind}. "busy" and
     *         "cooldown" are spam-protection drops and stay silent.
     */
    public String requestManualRepair(Snapshot s, Output out, boolean test) {
        if (isBusy()) return "busy";
        if (!test) {
            if (!runtimeEnabled) return "disabled";
            if (ticks < cooldownUntil) return "cooldown";
        }
        if (!s.playerActive) return "not in game";
        if (!s.canClick) return "container open";
        if (cfg.exeMode && s.nativeAvailable && !s.screenClear) {
            // the exe presses real keys and must not type into an open
            // screen. Chat (and the own inventory) usually close within a
            // few ticks of the command being sent - queue the request
            // briefly instead of failing it.
            pendingManual = true;
            pendingTest = test;
            pendingDeadline = ticks + 60; // 3 s
            return null;
        }
        return startManualFlow(s, out, test);
    }

    /**
     * Shared piece/slot selection for the manual trigger. Kept separate
     * from requestManualRepair so the queued path (a screen was open and
     * has now closed) reuses the exact same logic on a fresh snapshot.
     */
    private String startManualFlow(Snapshot s, Output out, boolean test) {
        // most damaged piece: lowest remaining durability in percent;
        // pieces at 100% (damage == 0) are never repaired
        int piece = -1;
        int bestPct = 101;
        int bestLost = -1;
        for (int i = 0; i < 4; i++) {
            ItemView v = s.armor[3 - i];
            if (!v.isPresent() || v.maxDamage <= 0 || v.damage <= 0) continue;
            int pctLeft = (v.maxDamage - v.damage) * 100 / v.maxDamage;
            if (pctLeft < bestPct || (pctLeft == bestPct && v.damage > bestLost)) {
                bestPct = pctLeft;
                bestLost = v.damage;
                piece = i;
            }
        }
        if (piece < 0) {
            return test ? "no damaged piece" : "nothing to repair";
        }
        // an EMPTY hotbar slot is required - v4 refuses cleanly instead of
        // stashing items around (the v2.x stash dance is gone for good)
        int e = -1;
        boolean mouseBound = false;
        for (int i = 0; i < 9; i++) {
            if (!s.hotbar[i].isPresent()) {
                if (cfg.exeMode && s.nativeAvailable && !hotbarKeyUsable(s, i)) {
                    mouseBound = true; // empty, but the helper cannot press it
                    continue;
                }
                e = i;
                break;
            }
        }
        if (e < 0) {
            return mouseBound ? "mouse bound slot" : "no empty hotbar slot";
        }
        if (test) {
            testActive = true;
            out.testLine("info", "TEST: holding the " + PIECE_NAMES[piece] + " ("
                    + s.armor[3 - piece].damage + "/" + s.armor[3 - piece].maxDamage
                    + " durability used, " + bestPct + "% left) - the [AR-TEST] verdict "
                    + "follows in a few seconds.");
        }
        startFlow(piece, e, s, out);
        if (state == S_IDLE) {
            // startFlow refused (defensive - both paths should always start)
            testActive = false;
            return "busy";
        }
        return null;
    }

    /** Human one-liner for a requestManualRepair reason, null = stay silent. */
    public static String reasonMessage(String reason) {
        if ("busy".equals(reason) || "cooldown".equals(reason)) return null;
        if ("disabled".equals(reason)) return "disabled - /armorrepair on to enable";
        if ("container open".equals(reason)) return "close the open container first";
        if ("not in game".equals(reason)) return "join a server first";
        if ("nothing to repair".equals(reason))
            return "your armor is already fully repaired";
        if ("no damaged piece".equals(reason))
            return "you are not wearing any damaged armor piece - the test needs one";
        if ("no empty hotbar slot".equals(reason))
            return "no empty hotbar slot - free one slot to repair";
        if ("mouse bound slot".equals(reason))
            return "the empty hotbar slot has no keyboard key - rebind it in Options > Controls";
        return reason;
    }

    /** Chat color kind for a reason ("fail" red, "info" gray, "warn" yellow). */
    public static String reasonKind(String reason) {
        if ("nothing to repair".equals(reason) || "no damaged piece".equals(reason)) {
            return "info";
        }
        if ("no empty hotbar slot".equals(reason) || "mouse bound slot".equals(reason)) {
            return "fail";
        }
        return "warn";
    }

    /**
     * Queue ONE /armorrepair test flow: a forced, fully narrated repair
     * cycle on the most-damaged equipped piece that ends with a PASS/FAIL
     * verdict. v4.2.2: the PASS verdict is the hold itself - the piece was
     * swapped into an empty staging slot and is HELD in the player's hand;
     * the flow sends no command, so there is no reply chain to prove.
     *
     * @return null when the test was queued/started, or the reason code.
     */
    public String beginTest(Snapshot s, Output out) {
        return requestManualRepair(s, out, true);
    }

    /**
     * True when a server reply is a PERMISSION refusal ("command.notPermitted",
     * "you do not have permission", "permission denied", ...). Kept as the
     * documented matcher for the config's failurePatterns - the hold-only
     * flow (v4.2.2) sends no command and reads no replies.
     */
    public static boolean isPermissionDenial(String plain) {
        if (plain == null || plain.isEmpty()) return false;
        String low = plain.toLowerCase();
        String[] marks = {
                "command.notpermitted", "notpermitted", "not permitted",
                "no permission", "not have permission", "don't have permission",
                "dont have permission", "do not have permission", "permission denied",
                "denied permission", "insufficient permission", "insufficient permissions",
                "lacks permission", "lack permission", "missing permission",
                "not authorized", "not enough permission",
        };
        for (String m : marks) {
            if (low.contains(m)) return true;
        }
        return false;
    }

    /** True when the plain (color-stripped) reply matches the success pattern. */
    public boolean matchesSuccessPattern(String plain) {
        if (successRegex == null || plain == null) return false;
        return successRegex.matcher(plain).find();
    }

    /** True when the plain reply contains one of the configured failure markers. */
    public boolean matchesFailurePattern(String plain) {
        if (plain == null) return false;
        String low = plain.toLowerCase();
        for (String f : cfg.failurePatterns) {
            if (!f.isEmpty() && low.contains(f.toLowerCase())) return true;
        }
        return false;
    }

    public Settings getSettings() {
        return cfg;
    }

    /** Hard-reset any active flow (world/player changed). */
    public void abort() {
        state = S_IDLE;
        step = 0;
        pendingManual = false;
    }

    // ---------------------------------------------------------------- engine

    public void tick(Snapshot s, Output out) {
        ticks++;

        if (state == S_IDLE) {
            tickIdle(s, out);
            return;
        }

        // ---- active flow guards
        if (!s.playerActive) {
            if (state == S_NATIVE) out.cancelNativeFlow();
            reset("player inactive (death/disconnect/world change); flow dropped", out);
            return;
        }

        // ---- v3.0.0: the external exe drives this flow; the brain only guards
        if (state == S_NATIVE) {
            if (ticks - nativeStartedAt > 1200) { // 60s hard cap; the flow has own timeouts
                out.cancelNativeFlow();
                reset("the native flow did not finish within 60s - dropped", out);
            }
            return;
        }

        // The hold-only flow (v4.2.2) reads no server replies - the command stage that consumed them is gone - so chat lines are ignored here.

        if (!s.canClick) {
            if (state != S_PAUSED) {
                out.log("warn", "foreign container open - flow paused, waiting for it to close "
                        + "(state " + stateName() + ")");
                resumeState = state; // resume exactly where we were
                state = S_PAUSED;
            }
            if (++pausedTicks > 1200) { // 60s with a chest open is enough
                emergencyAbort(out, s);
            }
            return;
        }
        if (state == S_PAUSED) {
            state = resumeState;
            pausedTicks = 0;
            out.log("info", "container closed - resuming the repair flow");
        }

        flowTicks++;

        switch (state) {
            case S_MOVE: stepMove(s, out); break;
            case S_VERIFY_MOVE: stepVerifyMove(s, out); break;
            case S_RESTORE: stepRestore(s, out); break;
            default: reset("illegal state " + state, out); break;
        }
    }

    private int resumeState = S_MOVE;

    // ------------------------------------------------------------------ idle

    private void tickIdle(Snapshot s, Output out) {
        if (!s.playerActive) {
            pendingManual = false;
            return;
        }
        if (!pendingManual) return;
        if (isBusy()) return; // a flow started another way - drop the queue
        if (ticks > pendingDeadline) {
            pendingManual = false;
            return;
        }
        if (!s.canClick) return;          // foreign container: keep waiting
        if (!s.screenClear) return;       // screen still open: keep waiting
        pendingManual = false;
        String err = startManualFlow(s, out, pendingTest);
        if (err != null) {
            String msg = reasonMessage(err);
            if (msg != null) out.chatLine(reasonKind(err), msg);
        }
    }

    private static String pct(ItemView v) {
        return String.valueOf(Math.max(0, (v.maxDamage - v.damage) * 100 / Math.max(1, v.maxDamage)));
    }

    private void startFlow(int armorIndex, int emptySlot, Snapshot s, Output out) {
        this.armorIndex = armorIndex;
        this.armorSlot = ARMOR_SLOTS[armorIndex];
        this.armorSnapshot = s.armor[3 - armorIndex];
        this.originalHeld = s.selectedHotbar;
        this.hotbarE = emptySlot;
        this.armorMoved = false;
        this.heldChanged = false;
        this.rollback = false;
        this.failReason = null;
        this.step = 0;
        this.retriesLeft = 2;
        this.reassertsLeft = 3;
        this.screenOpenByUs = false;
        this.screenOpenTries = 0;
        this.flowStartedAt = ticks;

        if (testActive) {
            out.log("info", "=== TEST MODE: exactly one piece, cooldown untouched ===");
        }

        // ---- v3.0.0: external-exe mode ----------------------------------
        if (cfg.exeMode && s.nativeAvailable) {
            out.log("info", "=== repair flow start (EXE mode): " + PIECE_NAMES[armorIndex]
                    + " " + armorSnapshot.damage + "/" + armorSnapshot.maxDamage + " ("
                    + pct(armorSnapshot) + "% left): the external helper posts real keys, "
                    + "the vanilla client sends the packets ===");
            if (out.startNativeFlow(armorIndex, hotbarE, s)) {
                nativeStartedAt = ticks;
                state = S_NATIVE;
                return;
            }
            out.log("warn", "helper exe could not be started - falling back to PACKET mode "
                    + "for this flow (check the console for the reason)");
            out.chatLine("warn", "Helper exe unavailable - using packet fallback");
        }

        out.log("info", "=== repair flow start: " + PIECE_NAMES[armorIndex] + " "
                + armorSnapshot.damage + "/" + armorSnapshot.maxDamage + " (" + pct(armorSnapshot)
                + "% left) ["
                + (cfg.guiAssist
                    ? "guiAssist on: the inventory screen opens for the swaps, like a player"
                    : "guiAssist OFF: headless clicks, no inventory screen") + "] ===");
        dumpInventory(s, out);

        out.log("info", "plan: swap " + PIECE_NAMES[armorIndex] + " (container slot "
                + armorSlot + ") with EMPTY hotbar slot " + hotbarE + "; held slot "
                + originalHeld + " stays untouched");
        state = S_MOVE;
        step = 0;
        waitUntil = flowTicks;
    }

    private static boolean hotbarKeyUsable(Snapshot s, int i) {
        return s.hotbarKeyUsable == null || s.hotbarKeyUsable[i];
    }

    private void dumpInventory(Snapshot s, Output out) {
        StringBuilder sb = new StringBuilder("inventory: ");
        for (int i = 0; i < 9; i++) {
            sb.append("hot[").append(i).append("]=");
            if (s.hotbar[i].isPresent()) sb.append(s.hotbar[i]); else sb.append("empty");
            sb.append(i == 8 ? "" : " ");
        }
        sb.append(" | held=").append(s.selectedHotbar);
        for (int i = 0; i < 4; i++) {
            sb.append(" | ").append(PIECE_NAMES[i]).append("=");
            if (s.armor[3 - i].isPresent()) sb.append(s.armor[3 - i]); else sb.append("empty");
        }
        out.log("debug", sb.toString());
    }

    // ------------------------------------------------------------------ move

    private void stepMove(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        // the one inviolable rule, re-checked at click time: a pickup can
        // fill the staging slot between selection and this click, and a
        // mode-2 swap with a non-empty slot relocates the displaced item
        // (the v1.x sword jump)
        if (s.hotbar[hotbarE].isPresent()) {
            fail(out, "hotbar slot " + (hotbarE + 1) + " is no longer empty (picked "
                    + "something up?) - nothing was clicked, nothing was moved");
            return;
        }
        // armor -> hotbar E (the only move: no stash dance in v4)
        if (!ensureScreen(s, out)) return;
        out.log("info", "click: swap " + PIECE_NAMES[armorIndex] + " (container slot "
                + armorSlot + ") with hotbar " + hotbarE + " [player-style number-key "
                + "swap; the server sees the armor enter the hotbar]");
        out.clickSwap(armorSlot, hotbarE);
        state = S_VERIFY_MOVE;
        step = 1;
        waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
    }

    private void stepVerifyMove(Snapshot s, Output out) {
        if (step == 1) {
            if (flowTicks < waitUntil) return;
            ItemView inArmorSlot = s.slotView(armorSlot);
            ItemView inE = s.slotView(36 + hotbarE);
            if (inE.sameStack(armorSnapshot) && !inArmorSlot.isPresent()) {
                armorMoved = true;
                out.log("info", "swap confirmed by the synced view: " + PIECE_NAMES[armorIndex]
                        + " is in hotbar " + hotbarE + ", armor slot " + armorSlot + " is empty");
                step = 4;
                // close the screen we opened BEFORE selecting the held item -
                // a player closes the inventory first, then presses the hotbar
                // key in game (with the screen open the same key would SWAP on
                // the hovered slot instead, GuiContainer.checkHotbarKeys)
                closeOurScreen(s, out);
                // select the armor as the held item, exactly like pressing its hotbar key
                if (s.selectedHotbar != hotbarE) {
                    out.log("info", "held: selecting hotbar " + hotbarE + " as the held item "
                            + "[player-style hotbar key]");
                    out.setHeld(hotbarE);
                    heldChanged = true;
                } else {
                    out.log("info", "held: hotbar " + hotbarE + " is already selected");
                }
                // v4.2.2: the piece is HELD - the flow ENDS here. No repair
                // command is sent (the 4.2.1 ghost-item failure: the mod-held
                // piece was never repaired by it), nothing is swapped back and
                // no potion is selected - the player repairs the piece
                // themselves and re-equips it when they are done.
                finish(out, s);
                return;
            }
            if (inArmorSlot.sameStack(armorSnapshot) && !inE.isPresent()) {
                // view still shows the original state - the swap was rejected/undone
                if (retriesLeft-- > 0) {
                    out.log("debug", "armor swap not visible yet (sync lag?), waiting longer");
                    waitUntil = flowTicks + delay(cfg.verifyDelayTicks);
                    return;
                }
                fail(out, "the server did not apply the armor swap (rejected/undone by the "
                        + "server" + lastRejectHint + ") - aborting; nothing else was moved"
                        + swapFailHint());
                return;
            }
            // anything else: unexpected content - bail out and describe it
            fail(out, "unexpected inventory state after the swap: armor slot=" + inArmorSlot
                    + " hotbar[" + hotbarE + "]=" + inE + " - aborting, will try to undo");
            return;
        }
        reset("verify_move step " + step, out);
    }

    // --------------------------------------------------------------- restore

    private void stepRestore(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        switch (step) {
            case 0: // armor back into its armor slot
                if (!armorMoved) { step = 2; return; }
                // same rule for the restore click: the armor slot must still
                // be empty (or already hold the piece), or the click would
                // displace whatever is there now
                if (s.slotView(armorSlot).isPresent()
                        && !s.slotView(armorSlot).sameType(armorSnapshot)) {
                    fail(out, "the armor slot " + armorSlot + " is occupied again - nothing "
                            + "was clicked; the " + PIECE_NAMES[armorIndex] + " is still in "
                            + "hotbar slot " + (hotbarE + 1));
                    return;
                }
                if (!ensureScreen(s, out)) return;
                out.log("info", "click: swap " + (rollback ? "(rollback) " : "") + "hotbar "
                        + hotbarE + " back into armor slot " + armorSlot
                        + " [player-style number-key swap]");
                out.clickSwap(armorSlot, hotbarE);
                step = 1;
                waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                return;
            case 1: {
                ItemView inArmor = s.slotView(armorSlot);
                if (inArmor.sameType(armorSnapshot)) {
                    out.log("info", "rolled back: " + PIECE_NAMES[armorIndex] + " back in armor slot "
                            + armorSlot + ", damage " + inArmor.damage + "/" + inArmor.maxDamage);
                    // v4.2.2: the restore only ever runs on the rollback path now
                    closeOurScreen(s, out); // last click of the flow done
                    step = 2;
                    return;
                }
                if (retriesLeft-- > 0) {
                    out.log("warn", "armor not back in its slot yet - re-sending the swap once");
                    out.clickSwap(armorSlot, hotbarE);
                    waitUntil = flowTicks + delay(cfg.verifyDelayTicks);
                    return;
                }
                out.log("error", "COULD NOT PUT THE " + PIECE_NAMES[armorIndex].toUpperCase()
                        + " BACK - it should still be in hotbar slot " + hotbarE
                        + ". Move it back by hand (open your inventory and press its hotbar key "
                        + "over the armor slot).");
                step = 2;
                return;
            }
            case 2: // final held slot: back to the pre-flow held item
                int target = originalHeld;
                if (heldChanged) {
                    out.log("info", "held: restoring the held slot to " + target
                            + " [player-style hotbar key]");
                }
                if (s.selectedHotbar != target) {
                    out.setHeld(target);
                }
                finish(out, s);
                return;
            default:
                reset("restore step overflow", out);
        }
    }

    // ------------------------------------------------------------- lifecycle

    private void fail(Output out, String reason) {
        this.failReason = reason;
        out.log("warn", "flow failed: " + reason);
        beginRollback(out, reason);
    }

    private void beginRollback(Output out, String reason) {
        rollback = true;
        state = S_RESTORE;
        step = 0;
        retriesLeft = 1;
        waitUntil = flowTicks;
        out.log("warn", "rolling back - only the steps that actually applied get undone: "
                + "armorMoved=" + armorMoved + " heldChanged=" + heldChanged);
    }

    private void finish(Output out, Snapshot s) {
        closeOurScreen(s, out); // never leave the player's inventory screen open
        long dur = ticks - flowStartedAt;
        cooldownUntil = ticks + cfg.cooldownTicks;
        if (testActive) {
            finishTest(out, dur);
            return;
        }
        if (rollback) {
            out.chatLine("fail", "Repair failed (" + PIECE_NAMES[armorIndex] + "): "
                    + failReason + " - inventory restored");
            out.log("warn", "=== repair FAILED for the " + PIECE_NAMES[armorIndex] + " after "
                    + dur + " ticks: " + failReason
                    + " - inventory restored ===");
        } else {
            // v4.2.2: the hold IS the success - the player repairs manually
            out.chatLine("success", PIECE_NAMES[armorIndex] + " is HELD in your hand (hotbar slot "
                    + (hotbarE + 1) + ") - repair it now (macro key or chat) and re-equip it"
                    + " when you are done");
            out.log("info", "=== hold DONE: " + PIECE_NAMES[armorIndex] + " is held in hotbar slot "
                    + (hotbarE + 1) + " after " + dur + " ticks ("
                    + String.format("%.1f", dur / 20.0)
                    + "s); no command was sent - the player repairs and re-equips ===");
        }
        state = S_IDLE;
    }

    /**
     * End of a /armorrepair test flow: print the verdict. Test flows are
     * completely neutral - no cooldown, no accounting (a diagnostic must
     * never change the mod's behaviour). v4.2.2: the PASS verdict is the
     * hold itself - the piece was swapped into an empty staging slot and
     * is HELD in the player's hand; no command was sent and no reply was
     * read, so there is no chain to prove. A FAIL still rolls the armor
     * back; a PASS leaves the piece in the staging slot for the player to
     * repair and re-equip by hand.
     */
    private void finishTest(Output out, long dur) {
        boolean moved = armorMoved;
        int piece = armorIndex;
        int slot = hotbarE;
        testActive = false;

        if (!rollback) {
            out.testLine("pass", "TEST PASS - the whole chain works: the " + PIECE_NAMES[piece] + " was swapped into hotbar slot " + (slot + 1) + " and is HELD in your hand (no command was sent - repair it now and re-equip it when you are done). Every other item is where it was.");
            // the hold itself is the PASS: the piece is in the staging
            // slot and HELD - no command was sent, no reply was read,
            // so there is no chain left to prove
            out.log("info", "=== TEST PASS (held) after " + dur + " ticks ===");
        } else {
            out.testLine("fail", "TEST FAILED - " + failReason + ". Steps reached: armor swapped=" + moved + "; the armor was rolled back.");
            // nothing else was moved anywhere - the rollback restored it
            out.log("warn", "=== TEST FAILED after " + dur + " ticks: " + failReason + " ===");
        }
        state = S_IDLE;
    }

    /**
     * v3.0.0: apply the outcome of an external-exe flow. Called by the host
     * on the CLIENT thread (the native flow finished on its executor).
     * Mirrors finish()/finishTest(): the cooldown, the chat one-liners and
     * the test verdicts. v4.2.2: the success is the hold itself - the piece
     * stays in the staging hotbar slot.
     */
    public void applyNativeResult(NativeResult r, Snapshot s, Output out) {
        if (state != S_NATIVE || r == null) {
            return; // stale result (flow was already cancelled/reset)
        }
        long dur = ticks - flowStartedAt;
        failReason = r.failReason;
        cooldownUntil = ticks + cfg.cooldownTicks;

        if (testActive) {
            boolean pass = r.success;
            if (pass) {
                out.testLine("pass", "TEST PASS (exe mode) - the helper played it like a real player: the " + PIECE_NAMES[armorIndex] + " was swapped into hotbar slot " + (hotbarE + 1) + " and is HELD in your hand (no command was sent - repair it now and re-equip it when you are done)." + (r.note != null ? " " + r.note + "." : ""));
                // the hold is the PASS - the same contract as the packet
                // mode's finishTest: the piece is in the staging slot and
                // held, no command was sent, no reply was read, so there
                // is no chain left to prove. Every other item is where it
                // was.
            } else {
                out.testLine("fail", "TEST FAILED (exe mode) - " + r.failReason + (r.note != null ? " " + r.note + "." : ""));
            }
            // one log line for both verdicts, exactly like finishTest()
            out.log(pass ? "info" : "warn", "=== TEST " + (pass ? "PASS" : "FAILED") + " (exe mode) after " + dur + " ticks: " + (r.success ? "held" : r.failReason) + " ===");

            // a diagnostic never changes the mod's behaviour
            testActive = false;
            state = S_IDLE;
            return;
        }

        if (!r.success) {
            out.chatLine("fail", "Repair failed (" + PIECE_NAMES[armorIndex] + "): " + (r.failReason != null ? r.failReason : "unknown reason"));
            // a MANUAL note is the player's own instruction sheet
            if (r.note != null && r.note.startsWith("MANUAL")) {
                out.chatLine("warn", r.note);
            }
            out.log("warn", "=== exe repair FAILED for the " + PIECE_NAMES[armorIndex] + " after " + dur + " ticks: " + r.failReason + (r.note != null ? " | " + r.note : "") + " ===");
        } else {
            // v4.2.2: the hold IS the success - the piece is already in the
            // player's hand; the repair and the re-equip are the player's
            out.chatLine("success", PIECE_NAMES[armorIndex] + " is HELD in your hand (hotbar slot " + (hotbarE + 1) + ") - repair it now (macro key or chat) and re-equip it when you are done");
            // nothing is swapped back and no potion is selected; the
            // repair and the re-equip are the player's own two steps
            out.log("info", "=== exe hold DONE: " + r.note + " (flow " + dur + " ticks) ===");
        }

        state = S_IDLE;
    }

    private void emergencyAbort(Output out, Snapshot s) {
        closeOurScreen(s, out); // never leave the player's inventory screen open
        if (heldChanged) {
            out.log("warn", "emergency: restoring the held slot to " + originalHeld);
            out.setHeld(originalHeld);
        }
        if (testActive) {
            testActive = false;
            out.testLine("fail", "TEST FAILED: a chest/GUI stayed open for 60s, so the flow "
                    + "gave up. The " + PIECE_NAMES[armorIndex] + " should still be in hotbar "
                    + "slot " + hotbarE + " - move it back by hand, close all GUIs and run "
                    + "the test again.");
            out.log("error", "test aborted: the container stayed open too long");
        } else {
            out.log("error", "gave up waiting for the container to close - the "
                    + PIECE_NAMES[armorIndex] + " is still in hotbar slot " + hotbarE
                    + ". Close the chest/GUI and it stays yours; move it back by hand.");
        }
        cooldownUntil = ticks + cfg.cooldownTicks;
        state = S_IDLE;
    }

    private void reset(String reason, Output out) {
        if (testActive) {
            testActive = false;
            out.testLine("fail", "TEST FAILED: interrupted - " + reason);
        }
        if (state != S_IDLE) {
            out.log("warn", "flow reset: " + reason);
        }
        closeOurScreen(null, out); // adapter no-ops unless a GuiInventory is open
        state = S_IDLE;
    }

    // ------------------------------------------------------------ gui assist

    /**
     * Gate before every swap click: with guiAssist the clicks are only sent
     * while the player's own inventory screen is open - exactly the state a
     * real player is in when pressing a hotbar key over an armor slot
     * (GuiContainer.checkHotbarKeys only runs there, and the vanilla client
     * announces the screen with C16 OPEN_INVENTORY / C0D CloseWindow). The
     * live SkyPVP server drops window clicks that arrive without it.
     *
     * @return true when the click may be sent now; false = the host was just
     *         asked to open the screen (or the flow failed) - try again later.
     */
    private boolean ensureScreen(Snapshot s, Output out) {
        if (!cfg.guiAssist || s.invScreenOpen) return true;
        if (screenOpenTries >= 10) {
            fail(out, "the inventory screen could not be kept open (closed again 10 times "
                    + "- are you pressing Esc?) - aborting");
            return false;
        }
        screenOpenTries++;
        screenOpenByUs = true;
        out.log("info", "gui: opening the inventory screen like pressing E "
                + "[player-style C16 OPEN_INVENTORY + GuiInventory]");
        out.openInventory();
        waitUntil = flowTicks + delay(Math.max(2, cfg.settleTicks));
        return false;
    }

    /**
     * Close the inventory screen this flow opened (never one the player
     * opened themselves). s == null means the screen state is unknown - then
     * the host's closeInventory() decides (it only closes a GuiInventory).
     */
    private void closeOurScreen(Snapshot s, Output out) {
        if (!cfg.guiAssist || !screenOpenByUs) return;
        screenOpenByUs = false;
        if (s == null || s.invScreenOpen) {
            out.log("info", "gui: closing the inventory screen like pressing E "
                    + "[player-style C0D CloseWindow(0)]");
            out.closeInventory();
        }
    }

    /** Hint appended to swap-rejection failures: what to try next. */
    private String swapFailHint() {
        if (cfg.guiAssist) {
            return " [the inventory screen WAS open while clicking - the server still dropped "
                    + "the click; an anti-cheat is likely blocking automated swaps, please "
                    + "report with logs/latest.log]";
        }
        return " [no inventory screen was open - servers like SkyPVP drop such 'headless' "
                + "window clicks; set guiAssist=true in config/armorrepair.cfg (the default), "
                + "then /armorrepair reload]";
    }

    // ------------------------------------------------------------------ util

    private int delay(int base) {
        if (!cfg.humanize || base <= 0) return base;
        return base + (int) (Math.random() * 3); // +0..2 ticks
    }

    /** Strips Minecraft color codes (paragraph sign variants) from a chat line. */
    public static String stripColors(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '§' && i + 1 < s.length()) {
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString().trim();
    }
}
