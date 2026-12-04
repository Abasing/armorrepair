package net.zaminmc.armorrepair;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Pure, Minecraft-free state machine for the armor repair flow.
 * v4.0.0 - manual repairs: every flow is triggered by the repair keybind or
 * /armorrepair repair and repairs exactly ONE piece - the equipped piece
 * with the LOWEST remaining durability (pieces at 100% are never touched).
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
 *   - chat  : EntityPlayerSP.sendChatMessage - identical to typing the
 *             command into chat.
 * No GUI is opened, the cursor is never touched, no mode-0 pickups, no
 * direct inventory writes. If the server rejects/undoes a swap the flow
 * rolls back ONLY what was actually applied and cools down; it never
 * escalates to click types that could relocate items.
 *
 * v4.0.0 spam protection: presses are drained by the keybind wrapper, a
 * short cooldown (cooldownTicks) runs after every flow, and requests while
 * a flow is running are dropped silently ("busy"). /armorrepair test keeps
 * the v2.1.0 semantics: ONE narrated diagnostic flow, PASS/FAIL verdict,
 * and a server PERMISSION denial counts as a PASS.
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

    public static final String VERSION = "4.3.0";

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
        /** Repair command sent to the server. */
        public final String command;
        /** Regex matched (case-insensitively, find()) against every server reply. */
        public final String successPattern;
        /** Substrings that mark an outright failure reply. */
        public final String[] failurePatterns;
        /** How long to wait for the server's reply, in ticks. */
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
        /**
         * v4.3.0 reserveHotbar: 1-9 reserves that hotbar slot as THE staging
         * slot - the armor swaps with it even when it holds an item (vanilla
         * relocates the displaced item to the first free inventory slot).
         * 0 = off: the staging slot must be empty (the v4.0 rule).
         */
        public final int reserveHotbarSlot;
        /**
         * v4.3.0 "Against The Odds": hold the piece on a failed REPAIR
         * (command stage) instead of re-wearing it. Default true.
         */
        public final boolean holdOnRepairFailure;

        public Settings(boolean enabled, String command, String successPattern,
                        String[] failurePatterns, int repairTimeoutTicks, int cooldownTicks,
                        int verifyDelayTicks, int stepDelayTicks, int settleTicks,
                        boolean humanize, boolean guiAssist, boolean exeMode,
                        boolean preferHealPotion) {
            this(enabled, command, successPattern, failurePatterns, repairTimeoutTicks,
                    cooldownTicks, verifyDelayTicks, stepDelayTicks, settleTicks,
                    humanize, guiAssist, exeMode, preferHealPotion, 0, true);
        }

        public Settings(boolean enabled, String command, String successPattern,
                        String[] failurePatterns, int repairTimeoutTicks, int cooldownTicks,
                        int verifyDelayTicks, int stepDelayTicks, int settleTicks,
                        boolean humanize, boolean guiAssist, boolean exeMode,
                        boolean preferHealPotion, int reserveHotbarSlot) {
            this(enabled, command, successPattern, failurePatterns, repairTimeoutTicks,
                    cooldownTicks, verifyDelayTicks, stepDelayTicks, settleTicks,
                    humanize, guiAssist, exeMode, preferHealPotion, reserveHotbarSlot,
                    true);
        }

        public Settings(boolean enabled, String command, String successPattern,
                        String[] failurePatterns, int repairTimeoutTicks, int cooldownTicks,
                        int verifyDelayTicks, int stepDelayTicks, int settleTicks,
                        boolean humanize, boolean guiAssist, boolean exeMode,
                        boolean preferHealPotion, int reserveHotbarSlot,
                        boolean holdOnRepairFailure) {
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
            this.reserveHotbarSlot = Math.max(0, Math.min(9, reserveHotbarSlot));
            this.holdOnRepairFailure = holdOnRepairFailure;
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

    // The active flow
    private int armorSlot = -1;          // container slot 5..8
    private int armorIndex = -1;         // 0=helmet..3=boots
    private ItemView armorSnapshot;
    /** v4.3.0: the staging slot's content at flow start - the swap-rejected
     *  detection for the reserved mode (a rejected swap changes NOTHING:
     *  armor still worn, reserved slot still holding its previous item). */
    private ItemView stageSnapshot;
    private int hotbarE = -1;            // hotbar index the armor is moved to
    private int originalHeld = -1;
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
        /**
         * v4.3.0 "Against The Odds": the REPAIR failed at the command stage
         * and the flow deliberately did NOT roll back - the piece stays in
         * the staging hotbar slot (in hand); the brain prints the red hold
         * line instead of "inventory restored".
         */
        public final boolean heldOnFailure;

        public NativeResult(boolean success, boolean permissionPass, boolean sawDurabilityDrop,
                            String failReason, String lastReply, String note) {
            this(success, permissionPass, sawDurabilityDrop, failReason, lastReply, note,
                    false);
        }

        public NativeResult(boolean success, boolean permissionPass, boolean sawDurabilityDrop,
                            String failReason, String lastReply, String note,
                            boolean heldOnFailure) {
            this.success = success;
            this.permissionPass = permissionPass;
            this.sawDurabilityDrop = sawDurabilityDrop;
            this.failReason = failReason;
            this.lastReply = lastReply;
            this.note = note;
            this.heldOnFailure = heldOnFailure;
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
     * v4.0.0 manual trigger: start ONE repair flow on the most damaged
     * equipped piece (the keybind and /armorrepair repair both come through
     * here). Pieces at 100% durability are never touched; the piece with
     * the LOWEST remaining durability in percent is repaired first, ties
     * fall back to the largest absolute damage.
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
        // staging slot selection. v4.3.0 reserveHotbar: the reserved slot
        // (1-9) is used even when it holds an item - vanilla mode-2 swaps
        // relocate the displaced item to the first free inventory slot, which
        // the relocation-target check below guarantees exists. Without a
        // reserved slot the v4.0 rule stands: an EMPTY hotbar slot is
        // required, refused cleanly before anything is clicked.
        int e = -1;
        boolean mouseBound = false;
        if (cfg.reserveHotbarSlot >= 1) {
            e = cfg.reserveHotbarSlot - 1;
            if (cfg.exeMode && s.nativeAvailable && !hotbarKeyUsable(s, e)) {
                return "mouse bound slot"; // the reserved slot has no keyboard key
            }
            if (!hasRelocationTarget(s, e)) {
                return "reserved slot no room";
            }
        } else {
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
        }
        if (test) {
            testActive = true;
            testPermissionPass = false;
            testDenyLine = null;
            testLastReply = null;
            out.testLine("info", "TEST: repairing the " + PIECE_NAMES[piece] + " ("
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
        if ("reserved slot no room".equals(reason))
            return "your reserved hotbar slot holds an item and your inventory is"
                    + " completely full - free one slot anywhere so the item can"
                    + " move aside";
        if ("mouse bound slot".equals(reason))
            return "the staging hotbar slot has no keyboard key - rebind it in"
                    + " Options > Controls";
        return reason;
    }

    /** Chat color kind for a reason ("fail" red, "info" gray, "warn" yellow). */
    public static String reasonKind(String reason) {
        if ("nothing to repair".equals(reason) || "no damaged piece".equals(reason)) {
            return "info";
        }
        if ("no empty hotbar slot".equals(reason) || "reserved slot no room".equals(reason)
                || "mouse bound slot".equals(reason)) {
            return "fail";
        }
        return "warn";
    }

    /**
     * Queue ONE /armorrepair test flow: a forced, fully narrated repair
     * cycle on the most-damaged equipped piece that ends with a PASS/FAIL
     * verdict. A server permission denial counts as a PASS (the chain
     * works; the account just lacks the repair permission - e.g. testing
     * on an alt).
     *
     * @return null when the test was queued/started, or the reason code.
     */
    public String beginTest(Snapshot s, Output out) {
        return requestManualRepair(s, out, true);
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
        this.stageSnapshot = s.hotbar[emptySlot];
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
                + armorSlot + ") with "
                + (reservedMode()
                    ? "RESERVED hotbar slot " + (hotbarE + 1)
                        + (s.hotbar[hotbarE].isPresent()
                            ? " (holds an item - vanilla moves it to the first free"
                                + " inventory slot)"
                            : " (empty - pure two-way swap)")
                    : "EMPTY hotbar slot " + hotbarE)
                + "; held slot " + originalHeld + " stays untouched");
        state = S_MOVE;
        step = 0;
        waitUntil = flowTicks;
    }

    private static boolean hotbarKeyUsable(Snapshot s, int i) {
        return s.hotbarKeyUsable == null || s.hotbarKeyUsable[i];
    }

    /** v4.3.0: true when this flow's staging slot IS the reserved slot. */
    private boolean reservedMode() {
        return cfg.reserveHotbarSlot >= 1 && cfg.reserveHotbarSlot == hotbarE + 1;
    }

    /**
     * v4.3.0 reserveHotbar guard: when the staging slot holds an item, the
     * vanilla mode-2 swap relocates that item through
     * InventoryPlayer.getFirstEmptyStack (hotbar scanned first, then the
     * main inventory). If NO slot anywhere is empty the swap silently does
     * nothing - and addItemStackToInventory could not place the item either.
     * The flow therefore refuses cleanly BEFORE pressing anything: an
     * occupied reserved slot needs at least one empty inventory slot.
     * An empty staging slot is always fine (pure two-way swap).
     */
    private static boolean hasRelocationTarget(Snapshot s, int stagingIndex) {
        if (!s.hotbar[stagingIndex].isPresent()) return true;
        for (int i = 0; i < 9; i++) {
            if (i != stagingIndex && !s.hotbar[i].isPresent()) return true;
        }
        for (int i = 0; i < 27; i++) {
            if (!s.main[i].isPresent()) return true;
        }
        return false;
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
        // (the v1.x sword jump).
        // v4.3.0 reserveHotbar: the reserved slot is ALLOWED to hold an item
        // - that is the whole feature - but the displaced item still needs a
        // free inventory slot to move to, or the swap silently does nothing.
        if (reservedMode()) {
            if (s.hotbar[hotbarE].isPresent() && !hasRelocationTarget(s, hotbarE)) {
                fail(out, "the item in reserved hotbar slot " + (hotbarE + 1)
                        + " has nowhere to go (no empty inventory slot anymore)"
                        + " - nothing was clicked, nothing was moved");
                return;
            }
        } else if (s.hotbar[hotbarE].isPresent()) {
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
            if (inE.sameStack(armorSnapshot) && (!inArmorSlot.isPresent()
                    || (reservedMode() && inArmorSlot.sameType(armorSnapshot)))) {
                // v4.3.0 reserveHotbar: when the reserved slot held another
                // piece of the SAME armor type, vanilla swaps it directly into
                // the armor slot (a pure two-way exchange) instead of
                // relocating it - the armor slot legitimately holds a same-type
                // stack now and the restore swap will exchange the two back.
                armorMoved = true;
                out.log("info", "swap confirmed by the synced view: " + PIECE_NAMES[armorIndex]
                        + " is in hotbar " + hotbarE + ", armor slot " + armorSlot
                        + (inArmorSlot.isPresent()
                            ? " holds the displaced " + PIECE_NAMES[armorIndex] + ""
                                + " (same type - will be swapped back into the reserved slot)"
                            : " is empty"));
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
            if (inArmorSlot.sameStack(armorSnapshot) && inE.sameStack(stageSnapshot)) {
                // view still shows the original state - the swap was rejected/undone.
                // stageSnapshot (v4.3.0) is the staging content the flow started with,
                // so "nothing changed anywhere" is true for BOTH modes: an empty
                // staging slot that stayed empty (the v4.0 rule) and a reserved slot
                // that still holds its previous item.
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
            routeCommandStageFailure(out, s, failReason);
            return;
        }
        if (flowTicks > commandAt + cfg.repairTimeoutTicks) {
            String reason = "no server reply within " + cfg.repairTimeoutTicks + " ticks ("
                    + (cfg.repairTimeoutTicks / 20) + "s) - no permission? command disabled? lag?";
            out.log("warn", "flow failed: " + reason);
            routeCommandStageFailure(out, s, reason);
        }
    }

    /**
     * v4.3.0 "Against The Odds": a failure of the REPAIR ITSELF (server
     * refusal, permission denial, timeout) after the piece is already held
     * does NOT re-wear it - the flow keeps holding it in the staging slot
     * and stops with one clean red chat line. Everything that failed BEFORE
     * the command stage (hover, swap, helper) still rolls back exactly as
     * before, and /armorrepair test still rolls back.
     */
    private void routeCommandStageFailure(Output out, Snapshot s, String reason) {
        this.failReason = reason;
        if (shouldHoldOnFailure(s)) {
            finishHold(out);
        } else {
            beginRollback(out, reason);
        }
    }

    /** True when this command-stage failure should HOLD the piece. */
    private boolean shouldHoldOnFailure(Snapshot s) {
        if (!cfg.holdOnRepairFailure) return false;
        if (testActive || rollback) return false;
        if (!armorMoved || commandAt < 0) return false;
        // the piece must actually be sitting in the staging slot right now
        return s.slotView(36 + hotbarE).sameType(armorSnapshot);
    }

    /**
     * The hold exit: NO swap-back, NO held-slot restore, NO potion select -
     * the piece stays where it is (in hand), the cooldown runs, one red
     * chat line tells the player exactly what to do.
     */
    private void finishHold(Output out) {
        closeOurScreen(null, out);
        long dur = ticks - flowStartedAt;
        cooldownUntil = ticks + cfg.cooldownTicks;
        out.chatLine("fail", "Repair failed (" + PIECE_NAMES[armorIndex] + "): "
                + failReason + " - the piece is HELD in your hand (hotbar slot "
                + (hotbarE + 1) + "): repair it and re-equip it manually.");
        out.log("warn", "=== repair failed at the command stage after " + dur + " ticks: "
                + failReason + " - HOLDING the piece (no rollback; Against The Odds) ===");
        state = S_IDLE;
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
                    if (inArmor.damage < armorSnapshot.damage) sawDurabilityDrop = true;
                    out.log("info", (rollback ? "rolled back: " : "re-equipped: ")
                            + PIECE_NAMES[armorIndex] + " back in armor slot " + armorSlot
                            + ", damage " + inArmor.damage + "/" + inArmor.maxDamage
                            + (inArmor.damage < armorSnapshot.damage
                                ? " (repaired by the server)" : ""));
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
            case 2: // final held slot: splash healing potion (hotbar only) or previous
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
                    + dur + " ticks: " + failReason + " - inventory restored ===");
        } else {
            out.chatLine("success", "Repaired " + PIECE_NAMES[armorIndex] + " ("
                    + String.format("%.1f", dur / 20.0) + "s)"
                    + (cfg.preferHealPotion && s.healPotionSlot >= 0
                        ? " - heal potion selected" : ""));
            out.log("info", "=== repair DONE: " + PIECE_NAMES[armorIndex] + " repaired and "
                    + "re-equipped in " + dur + " ticks ("
                    + String.format("%.1f", dur / 20.0)
                    + "s); every other slot untouched ===");
        }
        state = S_IDLE;
    }

    /**
     * End of a /armorrepair test flow: print the verdict. Test flows are
     * completely neutral - no cooldown, no accounting (a diagnostic must
     * never change the mod's behaviour).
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
                    + "Nothing was repaired; the armor was put back on.");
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
    }

    /**
     * v3.0.0: apply the outcome of an external-exe flow. Called by the host
     * on the CLIENT thread (the native flow finished on its executor).
     * Mirrors finish()/finishTest(): the cooldown, the chat one-liners and
     * the test verdicts.
     */
    public void applyNativeResult(NativeResult r, Snapshot s, Output out) {
        if (state != S_NATIVE || r == null) {
            return; // stale result (flow was already cancelled/reset)
        }
        long dur = ticks - flowStartedAt;
        failReason = r.failReason;
        sawDurabilityDrop = r.sawDurabilityDrop;
        cooldownUntil = ticks + cfg.cooldownTicks;

        if (testActive) {
            boolean pass = r.success || r.permissionPass;
            if (pass) {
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
            return;
        }

        if (!r.success) {
            if (r.heldOnFailure) {
                // v4.3.0 "Against The Odds": ONE clean red line - the piece
                // is held, the player takes over from here
                out.chatLine("fail", "Repair failed (" + PIECE_NAMES[armorIndex] + "): "
                        + (r.failReason != null ? r.failReason : "unknown reason")
                        + " - the piece is HELD in your hand (hotbar slot "
                        + (hotbarE + 1) + "): repair it and re-equip it manually.");
            } else {
                out.chatLine("fail", "Repair failed (" + PIECE_NAMES[armorIndex] + "): "
                        + (r.failReason != null ? r.failReason : "unknown reason"));
                if (r.note != null && r.note.startsWith("MANUAL")) {
                    out.chatLine("warn", r.note);
                }
            }
            out.log("warn", "=== exe repair FAILED for the " + PIECE_NAMES[armorIndex]
                    + " after " + dur + " ticks: " + r.failReason
                    + (r.note != null ? " | " + r.note : "") + " ===");
        } else {
            out.chatLine("success", "Repaired " + PIECE_NAMES[armorIndex] + " ("
                    + String.format("%.1f", dur / 20.0) + "s)"
                    + (r.note != null && r.note.contains("healing potion")
                        ? " - heal potion selected" : ""));
            out.log("info", "=== exe repair DONE: " + r.note + " (flow " + dur
                    + " ticks) ===");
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
            if (c == '\u00a7' && i + 1 < s.length()) {
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString().trim();
    }
}
