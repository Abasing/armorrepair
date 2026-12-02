package net.zaminmc.armorrepair;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Pure, Minecraft-free state machine for the automatic armor repair flow.
 * v2.0.0 - complete rewrite.
 *
 * THE ONE RULE THIS VERSION ENFORCES (learned from the live SkyPVP failure):
 * the armor is ONLY ever swapped with a hotbar slot that is EMPTY in the
 * server-synced view. Vanilla 1.8.9 Container.slotClick (mode 2, hotbar swap)
 * moves a non-armor item that cannot enter the armor slot - e.g. the sword
 * you are holding - to the FIRST EMPTY slot anywhere in the inventory
 * (InventoryPlayer.getFirstEmptyStack scans the hotbar first). That is exactly
 * the "my sword jumped to another slot and I was left hanging" bug. Swapping
 * armor <-> empty hotbar slot is a pure two-way exchange: nothing else moves.
 *
 * Everything the mod does is bit-for-bit what a player does:
 *   - swap  : window 0 click, mode 2 (number-key hotbar swap) via
 *             PlayerControllerMP.windowClick - identical to pressing 1-9 over
 *             a slot in the survival inventory screen.
 *   - held  : set inventory.currentItem and send C09PacketHeldItemChange -
 *             identical to pressing a hotbar key in game (the vanilla
 *             PlayerControllerMP.syncCurrentPlayItem path).
 *   - chat  : EntityPlayerSP.sendChatMessage - identical to typing the
 *             command into chat.
 * No GUI is opened, the cursor is never touched, no mode-0 pickups, no
 * direct inventory writes. If the server rejects/undoes a swap the flow
 * rolls back ONLY what was actually applied and cools down; it never
 * escalates to click types that could relocate items.
 *
 * v2.1.0 adds /armorrepair test (alias /repairarmor test): ONE forced,
 * fully narrated diagnostic flow on the most-damaged equipped piece that
 * ignores the threshold, prints a PASS/FAIL verdict, never touches the
 * failure counters - and counts a server PERMISSION denial
 * ("command.notPermitted", "you do not have permission", ...) as a PASS:
 * it proves the whole chain (swap -> hold -> command) works, the account
 * just lacks the repair permission (e.g. testing on an alt account).
 *
 * Success is confirmed by the server's chat reply (configurable pattern;
 * the default matches "SKYPVP » Your item in hand has been repaired."),
 * with the 8s timeout only as a fallback - a custom server core may repair
 * without ever syncing the new durability, and the swap-back itself forces
 * the true state to sync.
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

    public static final String VERSION = "2.2.0";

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
        /** Repair a piece when its remaining durability is <= this percent. */
        public final int thresholdPercent;
        /** Repair command sent to the server. */
        public final String command;
        /** Regex matched (case-insensitively, find()) against every server reply. */
        public final String successPattern;
        /** Substrings that mark an outright failure reply. */
        public final String[] failurePatterns;
        /** How long to wait for the server's reply, in ticks. */
        public final int repairTimeoutTicks;
        /** Cooldown before retrying the same armor slot after a failure. */
        public final int retryCooldownTicks;
        /** Ticks between scans of the armor slots. */
        public final int checkIntervalTicks;
        /** Ticks to wait after each click before trusting the synced view. */
        public final int verifyDelayTicks;
        /** Small pause between flow steps (looks human, lets syncs land). */
        public final int stepDelayTicks;
        /** Pause after the held-item change before sending the command. */
        public final int settleTicks;
        /** Add +-2 ticks of jitter to every wait (human-like). */
        public final boolean humanize;
        /** Abort auto-repair after this many consecutive failed flows (0 = never). */
        public final int maxConsecutiveFailures;
        /** Auto-resume after this many ticks of pause (0 = stay off until toggled). */
        public final int autoResumeTicks;
        /**
         * After a chat-confirmed repair whose durability never synced down
         * (server cores like SkyPVP repair without syncing), leave the piece
         * alone for this many ticks instead of re-repairing it forever.
         */
        public final int assumedRepairedTicks;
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

        public Settings() {
            this(true, 30, "/repair hand",
                    "(?i)(your item in hand has been repaired|has been repaired|repaired your)",
                    new String[]{
                            "do not have permission", "don't have permission",
                            "no permission", "not permitted", "command.notpermitted",
                            "permission denied", "insufficient permission",
                            "unknown command", "invalid command", "unknown or incomplete command",
                            "must be holding", "must hold", "nothing to repair",
                            "cannot repair", "can't repair", "cannot afford", "not enough"},
                    160, 200, 10, 4, 1, 1, true, 3, 6000, 6000, true, true, true);
        }

        /** v2.x-compatible constructor: packet mode, heal-potion preference on. */
        public Settings(boolean enabled, int thresholdPercent, String command,
                        String successPattern, String[] failurePatterns, int repairTimeoutTicks,
                        int retryCooldownTicks, int checkIntervalTicks, int verifyDelayTicks,
                        int stepDelayTicks, int settleTicks, boolean humanize,
                        int maxConsecutiveFailures, int autoResumeTicks, int assumedRepairedTicks,
                        boolean guiAssist) {
            this(enabled, thresholdPercent, command, successPattern, failurePatterns,
                    repairTimeoutTicks, retryCooldownTicks, checkIntervalTicks, verifyDelayTicks,
                    stepDelayTicks, settleTicks, humanize, maxConsecutiveFailures, autoResumeTicks,
                    assumedRepairedTicks, guiAssist, false, true);
        }

        public Settings(boolean enabled, int thresholdPercent, String command,
                        String successPattern, String[] failurePatterns, int repairTimeoutTicks,
                        int retryCooldownTicks, int checkIntervalTicks, int verifyDelayTicks,
                        int stepDelayTicks, int settleTicks, boolean humanize,
                        int maxConsecutiveFailures, int autoResumeTicks, int assumedRepairedTicks,
                        boolean guiAssist, boolean exeMode, boolean preferHealPotion) {
            this.enabled = enabled;
            this.thresholdPercent = Math.max(1, Math.min(99, thresholdPercent));
            this.command = command;
            this.successPattern = successPattern == null ? "" : successPattern;
            this.failurePatterns = failurePatterns == null ? new String[0] : failurePatterns;
            this.repairTimeoutTicks = Math.max(20, repairTimeoutTicks);
            this.retryCooldownTicks = Math.max(0, retryCooldownTicks);
            this.checkIntervalTicks = Math.max(1, checkIntervalTicks);
            this.verifyDelayTicks = Math.max(1, verifyDelayTicks);
            this.stepDelayTicks = Math.max(0, stepDelayTicks);
            this.settleTicks = Math.max(0, settleTicks);
            this.humanize = humanize;
            this.maxConsecutiveFailures = maxConsecutiveFailures;
            this.autoResumeTicks = autoResumeTicks;
            this.assumedRepairedTicks = Math.max(0, assumedRepairedTicks);
            this.guiAssist = guiAssist;
            this.exeMode = exeMode;
            this.preferHealPotion = preferHealPotion;
        }
    }

    // ------------------------------------------------------------------ state

    private static final int
            S_IDLE = 0, S_MOVE = 1, S_VERIFY_MOVE = 2, S_COMMAND = 3, S_WAIT_REPLY = 4,
            S_VERIFY_REPAIR = 5, S_RESTORE = 6, S_PAUSED = 7,
            S_NATIVE = 8; // v3.0.0: the external exe runs the flow

    private final Settings cfg;
    private final Pattern successRegex;

    /** Global tick counter, one per tick() call. */
    private long ticks = 0;
    /** Tick counter that only advances while the flow is running and unpaused. */
    private long flowTicks = 0;

    private boolean runtimeEnabled;
    private boolean autoPaused;
    private long autoPausedAt = -1;
    private boolean forcePassPending;

    // ---- /armorrepair test (v2.1.0) --------------------------------------
    /** beginTest() was called; the forced diagnostic flow starts on the next idle tick. */
    private boolean testPending;
    /** The currently running flow is a test flow (one piece, no counters). */
    private boolean testActive;
    /** The server denied the command for permission reasons -> the test still PASSES. */
    private boolean testPermissionPass;
    /** The denial line the server sent (for the verdict text). */
    private String testDenyLine;
    /** Last server reply during the test that matched no known pattern (for the FAIL hint). */
    private String testLastReply;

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

    private long nextScanTick = 0;
    private final long[] slotCooldownUntil = new long[4];
    /** assumed-repaired guard per piece (server did not sync the durability). */
    private final long[] slotGuardUntil = new long[4];
    private int consecutiveFailures = 0;

    // The active flow
    private int armorSlot = -1;          // container slot 5..8
    private int armorIndex = -1;         // 0=helmet..3=boots
    private ItemView armorSnapshot;
    private int hotbarE = -1;            // hotbar index the armor is moved to
    private int stashSlot = -1;          // container slot 9..35, or -1
    private ItemView stashSnapshot;      // item that was in hotbarE before stashing
    private int originalHeld = -1;
    private boolean stashApplied;
    private boolean armorMoved;
    private boolean heldChanged;
    private boolean repairConfirmed;
    private boolean rollback;
    /** true once the synced view actually showed the repaired durability. */
    private boolean sawDurabilityDrop;
    private String failReason;
    private long commandAt = -1;
    private long confirmAt = -1;
    private long flowStartedAt = -1;
    private String lastRejectHint = "";

    // ---- v3.0.0 native (exe) flow ------------------------------------------
    /** Tick at which the running native flow started (hard cap guard). */
    private long nativeStartedAt = -1;

    /** v3.0.0 outcome of an external-exe flow, produced by the NativeFlow. */
    public static final class NativeResult {
        public final boolean success;
        /** Test mode: the server denied the command for permission reasons. */
        public final boolean permissionPass;
        /** The synced view actually showed the repaired durability. */
        public final boolean sawDurabilityDrop;
        /** Null on success; short failure reason otherwise. */
        public final String failReason;
        /** Last unmatched server reply (test FAIL hint). */
        public final String lastReply;
        /** Extra info for the chat line (e.g. "held = heal potion slot 3"). */
        public final String note;

        public NativeResult(boolean success, boolean permissionPass, boolean sawDurabilityDrop,
                            String failReason, String lastReply, String note) {
            this.success = success;
            this.permissionPass = permissionPass;
            this.sawDurabilityDrop = sawDurabilityDrop;
            this.failReason = failReason;
            this.lastReply = lastReply;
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
            case S_COMMAND: return "COMMAND";
            case S_WAIT_REPLY: return "WAIT_REPLY";
            case S_VERIFY_REPAIR: return "VERIFY_REPAIR";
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
        if (v) {
            autoPaused = false;
            consecutiveFailures = 0;
        }
    }

    public boolean isAutoPaused() {
        return autoPaused;
    }

    public int getConsecutiveFailures() {
        return consecutiveFailures;
    }

    /** Queue a forced repair pass: any damaged armor piece is repaired once. */
    public void forceRepairPass() {
        forcePassPending = true;
        testPending = false;
        nextScanTick = 0;
    }

    /** True while a /armorrepair test flow is queued or running. */
    public boolean isTestRunning() {
        return testPending || testActive;
    }

    /**
     * Queue ONE /armorrepair test flow: a forced, fully narrated repair
     * cycle on the most-damaged equipped piece that ignores the threshold
     * and ends with a PASS/FAIL verdict. Test flows never touch the failure
     * counters, cooldowns or the auto-pause. A server permission denial
     * counts as a PASS (the chain works; the account just lacks the repair
     * permission - e.g. testing on an alt).
     *
     * @return null when the test was queued, or the reason why it was not.
     */
    public String beginTest() {
        if (testPending) return null; // already queued
        if (isBusy()) {
            return "a repair flow is already running (" + stateName()
                    + ") - wait for it to finish, then run the test again";
        }
        testPending = true;
        forcePassPending = false;
        nextScanTick = 0;
        return null;
    }

    /**
     * True when a server reply is a PERMISSION refusal ("command.notPermitted",
     * "you do not have permission", "permission denied", ...).
     * /armorrepair test counts these as a PASS: the whole chain obviously
     * worked, the account just lacks the repair permission.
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
        nextScanTick = ticks + cfg.checkIntervalTicks;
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

        // Replies (chat) are processed even while paused: chat is independent of
        // containers, and losing the server's confirmation would cause a false
        // timeout. flowTicks is frozen while paused, so the settle delays simply
        // stretch.
        handleReplies(s, out);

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
            case S_COMMAND: stepCommand(s, out); break;
            case S_WAIT_REPLY: stepWaitReply(s, out); break;
            case S_VERIFY_REPAIR: stepVerifyRepair(s, out); break;
            case S_RESTORE: stepRestore(s, out); break;
            default: reset("illegal state " + state, out); break;
        }
    }

    private int resumeState = S_MOVE;

    // ------------------------------------------------------------------ idle

    private void tickIdle(Snapshot s, Output out) {
        if (!s.playerActive) return;

        // ---- /armorrepair test: manual, bypasses the auto-pause and the
        // enabled switch (you want to diagnose exactly those states) ----
        if (testPending) {
            if (!s.canClick) {
                return; // a chest/GUI is open; the test waits for it to close
            }
            testPending = false;
            nextScanTick = ticks + cfg.checkIntervalTicks;
            if (autoPaused) {
                autoPaused = false;
                autoPausedAt = -1;
                out.log("info", "test requested - leaving the failure auto-pause");
            }
            int worst = -1;
            int worstPct = 101;
            for (int i = 0; i < 4; i++) {
                ItemView v = s.armor[3 - i];
                if (!v.isPresent() || v.maxDamage <= 0 || v.damage <= 0) continue;
                int left = (v.maxDamage - v.damage) * 100 / v.maxDamage;
                if (left < worstPct) {
                    worstPct = left;
                    worst = i;
                }
            }
            if (worst < 0) {
                out.testLine("fail", "TEST SKIPPED: you are not wearing any DAMAGED armor "
                        + "piece, so there is nothing to test with. Wear armor that has lost "
                        + "at least a little durability, then run /armorrepair test again.");
                return;
            }
            ItemView v = s.armor[3 - worst];
            testActive = true;
            testPermissionPass = false;
            testDenyLine = null;
            testLastReply = null;
            out.testLine("info", "TEST: forcing ONE repair flow on your " + PIECE_NAMES[worst]
                    + " (" + v.damage + "/" + v.maxDamage + " durability used, " + worstPct
                    + "% left) - the " + cfg.thresholdPercent + "% threshold is ignored for "
                    + "this one flow and nothing is counted as a failure. The [AR-TEST] "
                    + "verdict follows in a few seconds. "
                    + (cfg.guiAssist
                        ? "GUI assist is ON: your inventory screen opens for the swaps, "
                          + "exactly like pressing E."
                        : "GUI assist is OFF: clicks fly without any screen (set guiAssist=true "
                          + "in config/armorrepair.cfg if this server ignores them)."));
            startFlow(worst, s, out);
            if (state == S_IDLE) {
                // startFlow refused: no safe empty slot anywhere
                slotCooldownUntil[worst] = 0;
                testActive = false;
                out.testLine("fail", "TEST FAILED: every hotbar slot AND every inventory "
                        + "slot is full - there was nowhere to safely move the "
                        + PIECE_NAMES[worst] + ". Free one slot and run the test again.");
            }
            return;
        }

        if (autoPaused) {
            if (cfg.autoResumeTicks > 0 && autoPausedAt >= 0
                    && ticks - autoPausedAt > cfg.autoResumeTicks) {
                autoPaused = false;
                consecutiveFailures = 0;
                out.log("info", "auto-pause over, resuming armor repair");
            } else {
                return;
            }
        }
        if (!runtimeEnabled) return;
        if (ticks < nextScanTick) return;
        nextScanTick = ticks + cfg.checkIntervalTicks;

        if (!s.canClick) return; // chest open: nothing to do

        int found = -1;
        for (int i = 0; i < 4; i++) {
            // piece index i: 0=helmet..3=boots; the snapshot armor array is
            // armor[0]=boots..armor[3]=helmet, so piece i lives at armor[3-i].
            ItemView v = s.armor[3 - i];
            if (!v.isPresent() || v.maxDamage <= 0 || v.damage <= 0) continue;
            boolean needed = forcePassPending
                    || (v.maxDamage - v.damage) * 100 <= cfg.thresholdPercent * v.maxDamage;
            if (!needed) {
                if (forcePassPending || dbg()) {
                    out.log("debug", "scan: " + PIECE_NAMES[i] + " " + v.damage + "/" + v.maxDamage
                            + " (" + pct(v) + "% left) above threshold " + cfg.thresholdPercent
                            + "% - ok");
                }
                continue;
            }
            if (ticks < slotCooldownUntil[i]) {
                if (dbg()) {
                    out.log("debug", "scan: " + PIECE_NAMES[i] + " needs repair but slot is in the "
                            + "failure cooldown until tick " + slotCooldownUntil[i]);
                }
                continue;
            }
            if (ticks < slotGuardUntil[i]) {
                if (dbg()) {
                    out.log("debug", "scan: " + PIECE_NAMES[i] + " still shows " + v.damage + "/"
                            + v.maxDamage + " but the server confirmed its repair and never "
                            + "synced the durability - guarded until tick " + slotGuardUntil[i]);
                }
                continue;
            }
            found = i;
            break;
        }
        if (found < 0) {
            if (forcePassPending) {
                forcePassPending = false;
                out.log("info", "forced repair pass: no damaged armor piece found");
            }
            return;
        }
        startFlow(found, s, out);
    }

    private boolean dbg() {
        return true; // total debug: scan details at debug level
    }

    private static String pct(ItemView v) {
        return String.valueOf(Math.max(0, (v.maxDamage - v.damage) * 100 / Math.max(1, v.maxDamage)));
    }

    private void startFlow(int armorIndex, Snapshot s, Output out) {
        this.armorIndex = armorIndex;
        this.armorSlot = ARMOR_SLOTS[armorIndex];
        this.armorSnapshot = s.armor[3 - armorIndex];
        this.originalHeld = s.selectedHotbar;
        this.stashSlot = -1;
        this.stashSnapshot = null;
        this.stashApplied = false;
        this.armorMoved = false;
        this.heldChanged = false;
        this.repairConfirmed = false;
        this.sawDurabilityDrop = false;
        this.rollback = false;
        this.failReason = null;
        this.commandAt = -1;
        this.confirmAt = -1;
        this.step = 0;
        this.retriesLeft = 2;
        this.reassertsLeft = 3;
        this.screenOpenByUs = false;
        this.screenOpenTries = 0;
        this.flowStartedAt = ticks;

        if (testActive) {
            out.log("info", "=== TEST MODE: threshold ignored, exactly one piece, "
                    + "failure counters untouched ===");
        }

        // ---- v3.0.0: external-exe mode ----------------------------------
        if (cfg.exeMode && s.nativeAvailable) {
            if (!s.screenClear) {
                // a screen (chat/inventory/foreign gui) is open - pressing E
                // would type into it; wait for the next scan instead
                out.log("debug", "exe flow deferred: a screen is open right now");
                return;
            }
            int nativeSlot = -1;
            for (int i = 0; i < 9; i++) {
                if (!s.hotbar[i].isPresent() && hotbarKeyUsable(s, i)) {
                    nativeSlot = i;
                    break;
                }
            }
            if (nativeSlot < 0) {
                out.log("warn", "cannot run the exe flow: no EMPTY hotbar slot with a "
                        + "keyboard keybind (the helper cannot press mouse-bound slots and "
                        + "exe mode never stashes items like packet mode does). Free a hotbar "
                        + "slot (or bind its key on the keyboard) and it retries.");
                slotCooldownUntil[armorIndex] = ticks + cfg.retryCooldownTicks;
                return;
            }
            out.log("info", "=== repair flow start (EXE mode): " + PIECE_NAMES[armorIndex]
                    + " " + armorSnapshot.damage + "/" + armorSnapshot.maxDamage + " ("
                    + pct(armorSnapshot) + "% left, threshold " + cfg.thresholdPercent
                    + "%): the external helper posts real keys, the vanilla client sends "
                    + "the packets ===");
            if (out.startNativeFlow(armorIndex, nativeSlot, s)) {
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
                + "% left, threshold " + cfg.thresholdPercent + "%) ["
                + (cfg.guiAssist
                    ? "guiAssist on: the inventory screen opens for the swaps, like a player"
                    : "guiAssist OFF: headless clicks, no inventory screen") + "] ===");
        dumpInventory(s, out);

        // Choose the hotbar target: FIRST EMPTY hotbar slot (never a filled one!)
        int e = -1;
        for (int i = 0; i < 9; i++) {
            if (!s.hotbar[i].isPresent()) { e = i; break; }
        }
        if (e >= 0) {
            this.hotbarE = e;
            out.log("info", "plan: swap " + PIECE_NAMES[armorIndex] + " (container slot "
                    + armorSlot + ") with EMPTY hotbar slot " + e + "; held slot " + originalHeld
                    + " stays untouched; no stash needed");
        } else {
            // Hotbar full: temporarily stash the HELD item into the first empty
            // main-inventory slot (a clean slot<->slot swap, no relocations),
            // which frees the held slot for the armor.
            int m = -1;
            for (int i = 0; i < 27; i++) {
                if (!s.main[i].isPresent()) { m = i + 9; break; }
            }
            if (m < 0) {
                out.log("error", "cannot repair: every hotbar slot AND every inventory slot is "
                        + "full - nowhere to put the " + PIECE_NAMES[armorIndex] + " safely. "
                        + "Free one slot and it will retry.");
                slotCooldownUntil[armorIndex] = ticks + cfg.retryCooldownTicks;
                return;
            }
            this.hotbarE = originalHeld;
            this.stashSlot = m;
            this.stashSnapshot = s.hotbar[originalHeld];
            out.log("info", "plan: hotbar is full - stash the held " + stashSnapshot
                    + " (hotbar " + originalHeld + ") into empty container slot " + m
                    + ", put the " + PIECE_NAMES[armorIndex] + " into the freed hotbar slot "
                    + originalHeld + ", then swap both back afterwards");
        }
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
        switch (step) {
            case 0:
                if (!ensureScreen(s, out)) return;
                if (stashSlot >= 0) {
                    out.log("info", "click: swap container " + stashSlot + " (empty) with hotbar "
                            + hotbarE + " -> stashing the held item out of the way [player-style "
                            + "number-key swap]");
                    out.clickSwap(stashSlot, hotbarE);
                    step = 1;
                    waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                    return;
                }
                step = 2;
                return;
            case 1: // verify stash applied
                if (s.slotView(36 + hotbarE).isPresent() || !s.slotView(stashSlot).sameStack(stashSnapshot)) {
                    if (retriesLeft-- > 0) {
                        out.log("debug", "stash swap not visible yet (sync lag?), waiting longer");
                        waitUntil = flowTicks + delay(cfg.verifyDelayTicks);
                        return;
                    }
                    fail(out, "the stash swap never appeared in the synced inventory - the server "
                            + "rejected or ignored the click" + lastRejectHint + swapFailHint());
                    return;
                }
                stashApplied = true;
                out.log("info", "stash ok: held item now in container slot " + stashSlot
                        + ", hotbar " + hotbarE + " is free");
                retriesLeft = 2; // fresh retry budget for the armor swap verify
                step = 2;
                return;
            case 2: // armor -> hotbar E
                if (!ensureScreen(s, out)) return;
                out.log("info", "click: swap " + PIECE_NAMES[armorIndex] + " (container slot "
                        + armorSlot + ") with hotbar " + hotbarE + " [player-style number-key "
                        + "swap; the server sees the armor enter the hotbar]");
                out.clickSwap(armorSlot, hotbarE);
                state = S_VERIFY_MOVE;
                step = 3;
                waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                return;
            default:
                reset("move step overflow", out);
        }
    }

    private void stepVerifyMove(Snapshot s, Output out) {
        if (step == 3) {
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
                state = S_COMMAND;
                waitUntil = flowTicks + delay(cfg.settleTicks);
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
                        + "server" + lastRejectHint + ") - aborting WITHOUT sending the repair "
                        + "command; nothing else was moved" + swapFailHint());
                return;
            }
            // anything else: unexpected content - bail out and describe it
            fail(out, "unexpected inventory state after the swap: armor slot=" + inArmorSlot
                    + " hotbar[" + hotbarE + "]=" + inE + " - aborting, will try to undo");
            return;
        }
        reset("verify_move step " + step, out);
    }

    // --------------------------------------------------------------- command

    private void stepCommand(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        if (s.selectedHotbar != hotbarE) {
            if (reassertsLeft-- > 0) {
                out.log("warn", "held slot changed to " + s.selectedHotbar + " mid-flow (scroll / "
                        + "hotbar key) - re-selecting hotbar " + hotbarE + " before the command");
                out.setHeld(hotbarE);
                waitUntil = flowTicks + delay(cfg.settleTicks);
                return;
            }
            fail(out, "the held slot keeps changing mid-flow - aborting");
            return;
        }
        out.log("info", "chat: sending '" + cfg.command + "' [player-style chat message]");
        out.sendChat(cfg.command);
        commandAt = flowTicks;
        state = S_WAIT_REPLY;
    }

    private void handleReplies(Snapshot s, Output out) {
        for (String raw : s.replies) {
            String plain = stripColors(raw);
            out.log("info", "server chat: \"" + plain + "\"" + (plain.equals(raw) ? "" :
                    "  (raw: \"" + raw + "\")"));
            if (state == S_WAIT_REPLY && !repairConfirmed && failReason == null) {
                if (matchesSuccessPattern(plain)) {
                    repairConfirmed = true;
                    confirmAt = flowTicks;
                    out.log("info", "server confirmed the repair (matches the success pattern)");
                } else if (testActive && isPermissionDenial(plain)) {
                    // /armorrepair test: a permission denial PROVES the whole
                    // chain works (swap -> hold -> command reached the server
                    // and was answered); the account just lacks the repair
                    // permission (e.g. an alt). The test still PASSES - but the
                    // armor is rolled back, because nothing was repaired.
                    testPermissionPass = true;
                    testDenyLine = plain;
                    failReason = "permission denied by the server: \"" + plain + "\"";
                    out.testLine("info", "TEST: the server answered with a PERMISSION denial "
                            + "- on an account without the repair permission this counts as "
                            + "a PASS (the chain works); rolling the armor back");
                    out.log("warn", "test mode: permission denial counts as a PASS; "
                            + "rolling back");
                } else if (matchesFailurePattern(plain)) {
                    failReason = "server refused: \"" + plain + "\"";
                    out.log("warn", "server failure reply: \"" + plain + "\" - rolling back");
                } else if (testActive) {
                    testLastReply = plain; // unmatched line - quoted in a FAIL verdict
                }
            }
        }
    }

    private void stepWaitReply(Snapshot s, Output out) {
        // Secondary confirmation: the durability of the held piece dropping in
        // the server-synced view can only come from the server repairing it.
        // Servers that reply with a chat line (SkyPVP) are handled in
        // handleReplies; servers without any reply (vanilla-style) are
        // confirmed here.
        if (!repairConfirmed) {
            ItemView inE = s.slotView(36 + hotbarE);
            if (inE.sameType(armorSnapshot) && inE.damage < armorSnapshot.damage) {
                repairConfirmed = true;
                sawDurabilityDrop = true;
                confirmAt = flowTicks;
                out.log("info", "repair confirmed by the durability sync: "
                        + armorSnapshot.damage + " -> " + inE.damage + " damage");
            }
        }
        if (repairConfirmed) {
            if (flowTicks >= confirmAt + delay(cfg.settleTicks)) {
                state = S_VERIFY_REPAIR;
            }
            return;
        }
        if (failReason != null) {
            beginRollback(out, failReason);
            return;
        }
        if (flowTicks > commandAt + cfg.repairTimeoutTicks) {
            fail(out, "no server reply within " + cfg.repairTimeoutTicks + " ticks ("
                    + (cfg.repairTimeoutTicks / 20) + "s) - no permission? command disabled? lag?");
        }
    }

    // ---------------------------------------------------------------- verify

    private void stepVerifyRepair(Snapshot s, Output out) {
        ItemView inE = s.slotView(36 + hotbarE);
        if (inE.sameType(armorSnapshot)) {
            if (inE.damage < armorSnapshot.damage) {
                sawDurabilityDrop = true;
                out.log("info", "durability synced: " + armorSnapshot.damage + " -> "
                        + inE.damage + " damage on the " + PIECE_NAMES[armorIndex]);
            } else if (inE.damage == armorSnapshot.damage) {
                out.log("warn", "server confirmed the repair but hotbar " + hotbarE + " still "
                        + "shows " + inE.damage + " damage - the server core does not sync the "
                        + "repaired durability (known SkyPVP behaviour); trusting the reply");
            } else {
                out.log("warn", "damage went UP (" + armorSnapshot.damage + " -> " + inE.damage
                        + ")? continuing with the restore");
            }
        } else {
            out.log("warn", "the item in hotbar " + hotbarE + " is " + inE + " (expected the "
                    + PIECE_NAMES[armorIndex] + ") - the held slot changed mid-flow; restoring "
                    + "whatever is there");
        }
        state = S_RESTORE;
        step = 0;
        retriesLeft = 1;
        waitUntil = flowTicks;
    }

    // --------------------------------------------------------------- restore

    private void stepRestore(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        switch (step) {
            case 0: // armor back into its armor slot
                if (!armorMoved) { step = 3; return; }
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
                    if (inArmor.damage < armorSnapshot.damage) sawDurabilityDrop = true;
                    out.log("info", (rollback ? "rolled back: " : "re-equipped: ")
                            + PIECE_NAMES[armorIndex] + " back in armor slot " + armorSlot
                            + ", damage " + inArmor.damage + "/" + inArmor.maxDamage
                            + (inArmor.damage < armorSnapshot.damage
                                ? " (repaired by the server)" : ""));
                    if (!stashApplied) closeOurScreen(s, out); // last click of the flow done
                    step = 3;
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
                step = 3;
                return;
            }
            case 3: // unstash
                if (!stashApplied) { step = 5; return; }
                if (!ensureScreen(s, out)) return;
                out.log("info", "click: swap container " + stashSlot + " back with hotbar "
                        + hotbarE + " -> returning your held item [player-style number-key swap]");
                out.clickSwap(stashSlot, hotbarE);
                step = 4;
                waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                return;
            case 4: {
                if (s.slotView(36 + hotbarE).sameStack(stashSnapshot)) {
                    out.log("info", "held item back in hotbar " + hotbarE);
                    closeOurScreen(s, out); // last click of the flow done
                    step = 5;
                    return;
                }
                if (retriesLeft-- > 0) {
                    out.log("warn", "held item not back yet - re-sending the unstash swap once");
                    out.clickSwap(stashSlot, hotbarE);
                    waitUntil = flowTicks + delay(cfg.verifyDelayTicks);
                    return;
                }
                out.log("error", "HELD ITEM NOT RESTORED - it should be in container slot "
                        + stashSlot + ". Move it back by hand.");
                step = 5;
                return;
            }
            case 5: // final held slot: splash healing potion (hotbar only) or previous
                int target = originalHeld;
                if (!rollback && cfg.preferHealPotion && s.healPotionSlot >= 0
                        && s.healPotionSlot != hotbarE) {
                    target = s.healPotionSlot;
                    out.log("info", "held: selecting the splash healing potion in hotbar "
                            + target + " [player-style hotbar key] (preferHealPotion)");
                } else if (heldChanged) {
                    out.log("info", "held: " + (rollback ? "restoring" : "selecting")
                            + " the held slot to " + target + " [player-style hotbar key]");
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
        repairConfirmed = false;
        state = S_RESTORE;
        step = 0;
        retriesLeft = 1;
        waitUntil = flowTicks;
        out.log("warn", "rolling back - only the steps that actually applied get undone: "
                + "armorMoved=" + armorMoved + " stashApplied=" + stashApplied
                + " heldChanged=" + heldChanged);
    }

    private void finish(Output out, Snapshot s) {
        closeOurScreen(s, out); // never leave the player's inventory screen open
        long dur = ticks - flowStartedAt;
        if (testActive) {
            finishTest(out, dur);
            return;
        }
        if (rollback) {
            consecutiveFailures++;
            slotCooldownUntil[armorIndex] = ticks + cfg.retryCooldownTicks;
            out.chatLine("fail", "Repair failed (" + PIECE_NAMES[armorIndex] + "): "
                    + failReason + " - inventory restored, retry in "
                    + (cfg.retryCooldownTicks / 20) + "s");
            out.log("warn", "=== repair FAILED for the " + PIECE_NAMES[armorIndex] + " after "
                    + dur + " ticks: " + failReason + " - inventory restored, retrying this "
                    + "piece in " + cfg.retryCooldownTicks + " ticks ===");
            if (cfg.maxConsecutiveFailures > 0 && consecutiveFailures >= cfg.maxConsecutiveFailures) {
                autoPaused = true;
                autoPausedAt = ticks;
                out.chatLine("fail", "Auto-repair paused after " + consecutiveFailures
                        + " failures - /armorrepair on to re-enable");
                out.log("error", "auto-repair paused after " + consecutiveFailures
                        + " consecutive failures (server keeps refusing). "
                        + (cfg.autoResumeTicks > 0
                            ? "It resumes in " + (cfg.autoResumeTicks / 20) + "s, or use "
                            : "Use ")
                        + "/armorrepair on to re-enable immediately.");
            }
        } else {
            consecutiveFailures = 0;
            if (!sawDurabilityDrop && cfg.assumedRepairedTicks > 0) {
                slotGuardUntil[armorIndex] = ticks + cfg.assumedRepairedTicks;
                out.log("info", "the server never synced the repaired durability - assuming the "
                        + PIECE_NAMES[armorIndex] + " IS repaired and leaving it alone for "
                        + cfg.assumedRepairedTicks + " ticks (" + (cfg.assumedRepairedTicks / 20)
                        + "s) so it is not repaired again every few seconds");
            }
            out.chatLine("success", "Repaired " + PIECE_NAMES[armorIndex] + " ("
                    + String.format("%.1f", dur / 20.0) + "s)"
                    + (cfg.preferHealPotion && s.healPotionSlot >= 0
                        ? " - heal potion selected" : ""));
            out.log("info", "=== repair DONE: " + PIECE_NAMES[armorIndex] + " repaired and "
                    + "re-equipped in " + dur + " ticks ("
                    + String.format("%.1f", dur / 20.0) + "s); every other slot untouched ===");
        }
        state = S_IDLE;
        nextScanTick = ticks + cfg.checkIntervalTicks;
    }

    /**
     * End of a /armorrepair test flow: print the verdict. Test flows are
     * completely neutral to the production accounting - no failure counter,
     * no cooldown, no auto-pause (a diagnostic must never pause the mod).
     */
    private void finishTest(Output out, long dur) {
        boolean wasPermission = testPermissionPass;
        String denyLine = testDenyLine;
        String lastReply = testLastReply;
        boolean moved = armorMoved;
        boolean commandSent = commandAt >= 0;
        int piece = armorIndex;
        testActive = false;

        if (!rollback) {
            // the server actually repaired the piece
            if (!sawDurabilityDrop && cfg.assumedRepairedTicks > 0) {
                slotGuardUntil[piece] = ticks + cfg.assumedRepairedTicks;
                out.log("info", "test: the server never synced the repaired durability - "
                        + "guarding the " + PIECE_NAMES[piece] + " for "
                        + cfg.assumedRepairedTicks + " ticks like a normal repair");
            }
            out.testLine("pass", "TEST PASS - the whole chain works: the " + PIECE_NAMES[piece]
                    + " was swapped into the hotbar, held, \"" + cfg.command
                    + "\" was accepted and the server repaired it"
                    + (sawDurabilityDrop ? " (durability synced to 0)"
                            : " (confirmed by the server's reply)")
                    + ". Every other item is back where it was.");
            out.log("info", "=== TEST PASS (repaired) after " + dur + " ticks ===");
        } else if (wasPermission) {
            out.testLine("pass", "TEST PASS - the whole chain works: the " + PIECE_NAMES[piece]
                    + " was swapped into the hotbar, held, and \"" + cfg.command
                    + "\" reached the server. The server denied it ONLY because THIS "
                    + "ACCOUNT lacks the repair permission (" + (denyLine == null ? "permission"
                            : "\"" + denyLine + "\"") + "). On an account WITH the permission "
                    + "(e.g. your owner account) the piece would have been repaired. "
                    + "Nothing was repaired and nothing was counted as a failure; the "
                    + "armor was put back on.");
            out.log("info", "=== TEST PASS (permission denial - the chain works) after "
                    + dur + " ticks ===");
        } else {
            String hint = lastReply != null
                    ? " The server did answer, but the line matched no known pattern: \""
                      + lastReply + "\" - if that line means success, add it to "
                      + "successPattern in config/armorrepair.cfg."
                    : "";
            out.testLine("fail", "TEST FAILED - " + failReason + "." + hint + " Steps "
                    + "reached: armor swapped=" + moved + ", command sent=" + commandSent
                    + "; the armor was rolled back.");
            out.log("warn", "=== TEST FAILED after " + dur + " ticks: " + failReason + " ===");
        }
        state = S_IDLE;
        nextScanTick = ticks + cfg.checkIntervalTicks;
    }

    /**
     * v3.0.0: apply the outcome of an external-exe flow. Called by the host
     * on the CLIENT thread (the native flow finished on its executor).
     * Mirrors finish()/finishTest() accounting: failure counters, per-slot
     * cooldowns, the assumed-repaired guard and the test verdicts.
     */
    public void applyNativeResult(NativeResult r, Snapshot s, Output out) {
        if (state != S_NATIVE || r == null) {
            return; // stale result (flow was already cancelled/reset)
        }
        long dur = ticks - flowStartedAt;
        failReason = r.failReason;
        sawDurabilityDrop = r.sawDurabilityDrop;

        if (testActive) {
            boolean pass = r.success || r.permissionPass;
            if (pass) {
                if (r.success && !r.sawDurabilityDrop && cfg.assumedRepairedTicks > 0) {
                    slotGuardUntil[armorIndex] = ticks + cfg.assumedRepairedTicks;
                }
                out.testLine("pass", "TEST PASS (exe mode) - the helper clicked and typed "
                        + "like a real player: the " + PIECE_NAMES[armorIndex]
                        + " was swapped into the hotbar, held, and \"" + cfg.command
                        + "\" reached the server."
                        + (r.success
                            ? r.sawDurabilityDrop ? " The server repaired it (durability synced)."
                                    : " The server confirmed it by chat reply."
                            : " The server denied it ONLY because THIS ACCOUNT lacks the "
                                    + "repair permission - on an account with the permission "
                                    + "the piece would have been repaired.")
                        + (r.note != null ? " " + r.note + "." : "")
                        + " Everything was put back.");
            } else {
                String hint = r.lastReply != null
                        ? " The server did answer, but the line matched no known pattern: \""
                          + r.lastReply + "\" - if it means success, add it to successPattern "
                          + "in config/armorrepair.cfg."
                        : "";
                out.testLine("fail", "TEST FAILED (exe mode) - " + r.failReason + "." + hint
                        + (r.note != null ? " " + r.note + "." : ""));
            }
            out.log(pass ? "info" : "warn", "=== TEST " + (pass ? "PASS" : "FAILED")
                    + " (exe mode) after " + dur + " ticks: "
                    + (r.success ? "repaired" : r.failReason) + " ===");
            testActive = false;
            state = S_IDLE;
            nextScanTick = ticks + cfg.checkIntervalTicks;
            return;
        }

        if (!r.success) {
            consecutiveFailures++;
            slotCooldownUntil[armorIndex] = ticks + cfg.retryCooldownTicks;
            out.chatLine("fail", "Repair failed (" + PIECE_NAMES[armorIndex] + "): "
                    + (r.failReason != null ? r.failReason : "unknown reason"));
            if (r.note != null && r.note.startsWith("MANUAL")) {
                out.chatLine("warn", r.note);
            }
            out.log("warn", "=== exe repair FAILED for the " + PIECE_NAMES[armorIndex]
                    + " after " + dur + " ticks: " + r.failReason
                    + (r.note != null ? " | " + r.note : "") + " ===");
            if (cfg.maxConsecutiveFailures > 0 && consecutiveFailures >= cfg.maxConsecutiveFailures) {
                autoPaused = true;
                autoPausedAt = ticks;
                out.chatLine("fail", "Auto-repair paused after " + consecutiveFailures
                        + " failures - /armorrepair on to re-enable");
                out.log("error", "auto-repair paused after " + consecutiveFailures
                        + " consecutive exe-flow failures.");
            }
        } else {
            consecutiveFailures = 0;
            if (!r.sawDurabilityDrop && cfg.assumedRepairedTicks > 0) {
                slotGuardUntil[armorIndex] = ticks + cfg.assumedRepairedTicks;
                out.log("info", "the server confirmed the repair but never synced the "
                        + "durability - guarding the " + PIECE_NAMES[armorIndex] + " for "
                        + cfg.assumedRepairedTicks + " ticks");
            }
            out.chatLine("success", "Repaired " + PIECE_NAMES[armorIndex] + " ("
                    + String.format("%.1f", dur / 20.0) + "s)"
                    + (r.note != null && r.note.contains("healing potion")
                        ? " - heal potion selected" : ""));
            out.log("info", "=== exe repair DONE: " + r.note + " (flow " + dur
                    + " ticks) ===");
        }
        state = S_IDLE;
        nextScanTick = ticks + cfg.checkIntervalTicks;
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
            slotCooldownUntil[armorIndex] = ticks + cfg.retryCooldownTicks;
            consecutiveFailures++;
        }
        state = S_IDLE;
        nextScanTick = ticks + cfg.checkIntervalTicks;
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
        nextScanTick = ticks + cfg.checkIntervalTicks;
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
            if (c == '\u00a7' && i + 1 < s.length()) {
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString().trim();
    }
}
