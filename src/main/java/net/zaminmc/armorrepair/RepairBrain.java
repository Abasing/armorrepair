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
 * v4.3.1 RESTORATION VERIFICATION + OCCUPIED-STAGING SWAP (reliability):
 * the wear-back is only CONFIRMED when the synced view shows BOTH sides -
 * the repaired piece at its destination (armor slot) AND the staging slot
 * no longer holding it - and finish() derives the outcome wording from the
 * same state: a restoration that did not land is reported as a FAILURE that
 * names the slot the piece still sits in, never a success line. The
 * "no empty hotbar slot" refusal is gone: with the staging slot occupied
 * and no free hotbar slot, the flow swaps the armor DIRECTLY with the
 * occupier through the same number-key swap (vanilla 1.8.9 relocates the
 * occupier via addItemStackToInventory - the first free inventory slot - or
 * pure-swaps same-type armor; a completely full inventory makes the click a
 * clean no-op that the verification catches). The player manages their own
 * inventory space; the outcome line tells them where their item went. The
 * chat budget is two lines per cycle: the pre-swap hint (now including the
 * "repair it there, it goes back on automatically" prompt) and the outcome;
 * everything else - the bottle drop, the exe fallback, the player's own
 * re-equip, auto-trigger bookkeeping - lives in the log/console only.
 *
 * v4.4.0 THE THREE REPAIR MODES (config "mode", /armorrepair mode):
 * MANUAL (default) - Y stages + holds; the player repairs (macro key or
 * chat) and the piece goes back on when the damage drops. SEMI - Y stages
 * + holds and the flow then sends the repair command ITSELF, twice (the
 * chat-Enter packet; the second send catches the ghost-item race), then
 * wears the piece back. FULL - like SEMI plus the flow starts itself under
 * autoRepairBelow percent. The watch/verification/restore machinery below
 * is shared by all three.
 *
 * v4.4.1 SEMI/SEND RELIABILITY (exe mode): every send of the double send
 * is verified through the MacroSend marker (the tick drain records the
 * exact command it sent); a posted macro key press that never lands
 * recovers through the direct chat-Enter mirror fallback (the identical
 * C01 packet, the 4.2.1 machinery), the LIVE macro keybind is read at
 * send time, and a mouse-bound macro key sends directly instead of
 * waiting out a dead watch. The packet path is unchanged - its sends are
 * mod code that cannot be swallowed.
 *
 * v4.3.0 REPAIR AUTOMATION (configurable, default on): the flow no longer
 * ends at the hold. With autoWearBack the brain WATCHES the held piece's
 * synced durability; the player's macro key (default TAB) repairs it and
 * the moment the damage drops the piece is swapped back into its armor
 * slot and the held item is restored. When nothing happens within
 * repairWaitTicks the piece is re-equipped UNREPAIRED with a clear warning
 * (armor off the body mid-fight is worse than armor on it unrepaired).
 * The staging slot is the configured repairSlot (default 3): if it holds
 * an item, that item is first swapped into the LAST empty hotbar slot and
 * returned there after the wear-back - a deterministic relocation the
 * player is told about, never vanilla's getFirstEmptyStack jump.
 * With autoRepairBelow the flow also triggers ITSELF when the most
 * damaged worn piece falls under the configured durability percent -
 * with a chat hint BEFORE anything is swapped.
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

    public static final String VERSION = "4.4.1";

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
        /**
         * v4.3.0: first hotbar slot holding an EMPTY glass bottle (the
         * leftover of a drunk potion), -1 = none. A WATER bottle is a
         * potion item, never a bottle - the host computes this so the
         * pure brain never needs Minecraft item knowledge.
         */
        public final int bottleSlot;
        /**
         * v4.3.0: ticks since the player last attacked/used an item/was
         * hurt (Integer.MAX_VALUE when never). The bottle drop only runs
         * when the player is calm - it swaps the held item and must never
         * fight the player's spam clicking for the hand.
         */
        public final int ticksSinceCombat;

        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies) {
            this(playerActive, canClick, invScreenOpen, selectedHotbar, hotbar, main, armor,
                    replies, false, false, null, -1, -1, Integer.MAX_VALUE);
        }

        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies,
                        boolean screenClear, boolean nativeAvailable,
                        boolean[] hotbarKeyUsable, int healPotionSlot) {
            this(playerActive, canClick, invScreenOpen, selectedHotbar, hotbar, main, armor,
                    replies, screenClear, nativeAvailable, hotbarKeyUsable, healPotionSlot,
                    -1, Integer.MAX_VALUE);
        }

        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies,
                        boolean screenClear, boolean nativeAvailable,
                        boolean[] hotbarKeyUsable, int healPotionSlot,
                        int bottleSlot, int ticksSinceCombat) {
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
            this.bottleSlot = bottleSlot;
            this.ticksSinceCombat = ticksSinceCombat;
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

        /**
         * v4.3.0: drop ONE item of the held stack - exactly the vanilla Q
         * press (EntityPlayerSP.dropOneItem(false), the C07 DROP_ITEM packet
         * + the local EntityItem, the same code a real key press runs).
         */
        void dropHeldItem();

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
         * the background executor. v4.3.0: the flow also relocates the
         * staging slot's occupier when the configured repairSlot is occupied
         * (fallbackSlot >= 0 with the displaced stack view) and puts it back
         * after the wear-back. Returns false when the helper could not be
         * started (the brain then falls back to the packet flow).
         */
        boolean startNativeFlow(int armorIndex, int hotbarE, int fallbackSlot,
                                ItemView displacedView, Snapshot snapshotAtStart);

        /**
         * v4.3.0: launch the external-exe BOTTLE DROP on the background
         * executor: select the bottle slot with a real key press, press the
         * drop key (one item), select the previous held slot again. The mod
         * verifies every step through the port - the exe only ever posts
         * keys. Returns false when the helper could not be started (the
         * brain falls back to the packet-mode drop).
         */
        boolean startNativeDrop(int bottleSlot, ItemView bottleView, int originalHeld,
                                Snapshot snapshotAtStart);

        /** v3.0.0: cancel a running native flow (world/player changed). */
        void cancelNativeFlow();

        /** v4.3.0: cancel a running exe bottle drop (world/player changed). */
        void cancelNativeDrop();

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

        /**
         * v4.3.0: the staging hotbar slot (0-8; the config stores 1-9).
         * The piece is swapped into THIS slot. When it holds an item, that
         * item first moves to the last empty hotbar slot (announced, and
         * returned after the wear-back) - never a vanilla relocation jump.
         */
        public final int repairSlotIndex;
        /**
         * v4.3.0: watch the held piece after the swap and re-equip it
         * automatically once its durability recovers. false = the v4.2.2
         * hold-only flow - no config path selects it anymore (all three
         * v4.4.0 modes watch and wear back); kept for the headless suite,
         * which pins the hold-only contract with it.
         */
        public final boolean autoWearBack;
        /**
         * v4.4.0: the active repair mode ({@link #MODE_MANUAL},
         * {@link #MODE_SEMI} or {@link #MODE_FULL}).
         */
        public final int mode;
        /** Derived: semi and full send the repair command from the flow. */
        public final boolean autoSend;
        /**
         * v4.4.0: the LWJGL keycode of the repair MACRO key, snapshotted
         * when the settings were built. v4.4.1: the exe flow no longer uses
         * it - it reads the LIVE keybind at send time through
         * {@code GamePort.macroKeyVk} (a mid-session rebind without a
         * reload must not send the command to a dead key); kept as part of
         * the pure settings snapshot for the headless suite.
         */
        public final int macroKeyCode;
        /**
         * v4.3.0: how long the watch waits for the repair, in ticks
         * (clamped to >= 60 = 3 s).
         */
        public final int repairWaitTicks;
        /**
         * v4.3.0: when the watch times out without a repair, re-equip the
         * piece anyway (with a clear "NOT repaired" warning). false = keep
         * holding it (the v4.2.2 behaviour) until the player does something.
         */
        public final boolean wearBackOnTimeout;
        /**
         * v4.3.0: start the flow automatically when the most damaged worn
         * piece has LESS remaining durability than this percent (0 = off).
         * A chat hint names the piece and the staging slot before anything
         * is swapped.
         */
        public final int autoRepairBelowPct;
        /**
         * v4.3.0: after an automatic flow that ended WITHOUT a confirmed
         * repair, wait this many ticks before the next automatic one
         * (protects against a swap/hold/timeout loop mid-fight).
         */
        public final int autoRetryTicks;
        /**
         * v4.3.0: when the player is calm (no attacks, item uses or damage
         * for a couple of seconds), hold-and-drop ONE empty glass bottle
         * from the hotbar - the leftover of a drunk potion. Never touches
         * potions (a water bottle is a potion item, not a bottle).
         */
        public final boolean dropEmptyBottles;

        public Settings(boolean enabled, String command, String successPattern,
                        String[] failurePatterns, int repairTimeoutTicks, int cooldownTicks,
                        int verifyDelayTicks, int stepDelayTicks, int settleTicks,
                        boolean humanize, boolean guiAssist, boolean exeMode,
                        boolean preferHealPotion, int repairSlotIndex, boolean autoWearBack,
                        int repairWaitTicks, boolean wearBackOnTimeout,
                        int autoRepairBelowPct, int autoRetryTicks, boolean dropEmptyBottles,
                        int mode, int macroKeyCode) {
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
            this.repairSlotIndex = Math.max(0, Math.min(8, repairSlotIndex));
            this.autoWearBack = autoWearBack;
            this.repairWaitTicks = Math.max(60, repairWaitTicks);
            this.wearBackOnTimeout = wearBackOnTimeout;
            this.autoRepairBelowPct = Math.max(0, Math.min(99, autoRepairBelowPct));
            this.autoRetryTicks = Math.max(0, autoRetryTicks);
            this.dropEmptyBottles = dropEmptyBottles;
            this.mode = mode == MODE_SEMI || mode == MODE_FULL ? mode : MODE_MANUAL;
            this.autoSend = this.mode != MODE_MANUAL;
            this.macroKeyCode = macroKeyCode;
        }
    }

    // ------------------------------------------------------------------ state

    private static final int
            S_IDLE = 0, S_MOVE = 1, S_VERIFY_MOVE = 2, S_RESTORE = 3,
            S_PAUSED = 4,
            S_NATIVE = 5, // v3.0.0: the external exe runs the flow
            S_WATCH = 6,  // v4.3.0: piece held, watching for the repair
            S_RELOCATE = 7, // v4.3.0: move the staging slot's occupier away first
            S_BOTTLE = 8,   // v4.3.0: packet-mode bottle drop op
            S_DROP = 9,     // v4.3.0: exe-mode bottle drop op (waiting for the result)
            S_SEND = 10;    // v4.4.0: semi/full mode - the flow sends the repair
                            // command itself (twice, see stepSend)

    /**
     * v4.4.0 THE THREE REPAIR MODES (config key "mode"):
     *
     *   MANUAL - Y stages the most damaged piece into the repair slot and
     *            holds it; YOU repair it (macro key or chat) and the flow
     *            wears it back when the damage drops. No command is ever
     *            sent by the flow. autoRepairBelow has no effect.
     *
     *   SEMI   - Y stages the piece, holds it, and the flow then sends the
     *            configured repair command TWICE itself (the exact chat-Enter
     *            packet; the second send catches the ghost-item race where the
     *            first one repairs nothing), then wears the piece back when
     *            the damage drops. autoRepairBelow has no effect.
     *
     *   FULL   - like SEMI, and the flow also starts ITSELF when the most
     *            damaged worn piece falls under autoRepairBelow percent.
     *
     * All three wear the piece back the same verified way; the differences
     * are only WHO triggers the flow and WHO sends the repair command.
     */
    public static final int MODE_MANUAL = 0;
    public static final int MODE_SEMI = 1;
    public static final int MODE_FULL = 2;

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

    // ---- v4.3.0 staging slot relocation (the configured slot was occupied) -
    /** The stack that was in the staging slot before the flow (null = slot empty). */
    private ItemView displaced;
    /** The empty hotbar slot the displaced stack was moved to (-1 = none). */
    private int fallbackSlot = -1;
    /** The relocation click was applied (the stack is now in fallbackSlot). */
    private boolean displacedMoved;
    /**
     * v4.3.1: the staging slot was occupied and NO empty hotbar slot exists
     * anywhere - the flow swaps the armor DIRECTLY with the occupied staging
     * slot (the plain number-key swap) instead of refusing. vanilla 1.8.9
     * displaces the occupier through addItemStackToInventory (the first
     * free inventory slot, hotbar scanned first) or pure-swaps it when it is
     * itself armor of the same type; a completely full inventory makes the
     * click a clean no-op that the verification catches. The player asked
     * for exactly this: no empty-slot requirement, they manage the space.
     */
    private boolean occupiedSwap;
    /** Container slots (5-44) that already held the displaced id before the swap. */
    private boolean[] displacedBefore;
    /** Container slot the displaced occupier landed on after the swap (-1 = unknown). */
    private int displacedLandedSlot = -1;

    // ---- v4.3.1 wear-back verification --------------------------------------
    /** The exact staging-slot stack when the restore started (the repaired piece). */
    private ItemView stagedAtRestore;
    /**
     * v4.3.1: the restore swap was issued but the piece is still sitting in
     * the staging slot (or off-body entirely) after the bounded retries -
     * the flow must NEVER report success for an unverified restoration, and
     * the item stays tracked (the failure line names the slot it sits in).
     */
    private boolean restoreFailed;

    // ---- v4.3.0 wear-back watch ---------------------------------------------
    /** Damage of the held piece when the watch started. */
    private int watchStartDamage;
    /** flowTick at which the watch gives up. */
    private long watchDeadline;
    /** How the watch ended: "repaired", "timeout", "player", "gone" or null. */
    private String outcome;

    // ---- v4.3.0 automatic trigger -------------------------------------------
    /** The running/last flow was started by the auto trigger. */
    private boolean autoRequested;
    /** Earliest tick for the next automatic flow (backoff after failures). */
    private long autoRetryUntil = 0;
    /** The displaced stack could not be returned to the staging slot. */
    private boolean chatDisplacedLeft;

    // ---- v4.3.0 bottle drop -------------------------------------------------
    /** The hotbar slot holding the empty bottle being dropped. */
    private int bottleSlot = -1;
    /** The verified bottle stack (id/count) at op start. */
    private ItemView bottleView;
    /** The held slot to restore after the drop. */
    private int bottleHeldRestore = -1;
    /** True once the op changed the held slot (for the abort restore). */
    private boolean bottleHeldChanged;
    /** Tick at which the running exe drop started (hard cap guard). */
    private long dropStartedAt = -1;

    // ---- v3.0.0 native (exe) flow ------------------------------------------
    /** Tick at which the running native flow started (hard cap guard). */
    private long nativeStartedAt = -1;

    /** Outcome of an external-exe flow, produced by the NativeFlow. */
    public static final class NativeResult {
        public final boolean success;
        /** Null on success; short failure reason otherwise. */
        public final String failReason;
        /** Extra info for the chat line (e.g. the slot the piece is held in). */
        public final String note;
        /** v4.3.0: print the note as a warning (yellow) instead of success (green). */
        public final boolean warn;
        /**
         * v4.3.1: true when the flow claims the piece was re-equipped (the
         * wear-back ran) - the brain VERIFIES this against the fresh synced
         * snapshot before echoing any "back on your body" line (attempted
         * vs confirmed successful).
         */
        public final boolean worn;

        public NativeResult(boolean success, String failReason, String note) {
            this(success, failReason, note, false, false);
        }

        public NativeResult(boolean success, String failReason, String note, boolean warn) {
            this(success, failReason, note, warn, false);
        }

        public NativeResult(boolean success, String failReason, String note, boolean warn,
                            boolean worn) {
            this.success = success;
            this.failReason = failReason;
            this.note = note;
            this.warn = warn;
            this.worn = worn;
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
            case S_WATCH: return "WATCH(piece held, waiting for the repair)";
            case S_RELOCATE: return "RELOCATE(step " + step + ")";
            case S_BOTTLE: return "BOTTLE(step " + step + ")";
            case S_DROP: return "DROP(exe bottle drop running)";
            case S_SEND: return "SEND(repair command)";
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
     * v4.3.0 automatic trigger: start the flow when the most damaged worn
     * piece falls under {@code autoRepairBelowPct} (0 = off). Everything the
     * manual trigger checks still applies (cooldown, busy, screens); an
     * automatic flow announces itself in the pre-swap hint ("auto: ...").
     * After a flow that ended WITHOUT a confirmed repair the brain backs off
     * for {@code autoRetryTicks} so a fight never turns into a swap loop.
     *
     * @return null when the flow started/queued; a lowercase reason code
     *         otherwise ("busy"/"cooldown"-style codes stay silent)
     */
    public String requestAutoRepair(Snapshot s, Output out) {
        // v4.4.0: the automatic trigger belongs to FULL mode only
        if (cfg.mode != MODE_FULL || cfg.autoRepairBelowPct <= 0) return "busy";
        if (isBusy() || pendingManual || !runtimeEnabled || testActive) return "busy";
        if (ticks < cooldownUntil || ticks < autoRetryUntil) return "busy";
        if (!s.playerActive || !s.canClick) return "busy";
        // most damaged worn piece, same rule as the manual trigger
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
        if (piece < 0 || bestPct >= cfg.autoRepairBelowPct) return "busy";
        autoRequested = true;
        String err = requestManualRepair(s, out, false);
        if (err != null) {
            autoRequested = false;
            autoRetryUntil = ticks + cfg.autoRetryTicks;
            // v4.3.1: console only - an automatic trigger that could not even
            // start is bookkeeping, not something the player must react to
            out.log("warn", "auto repair failed to start: " + reasonMessage(err));
        }
        return err;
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
        // v4.3.0: the staging slot is the CONFIGURED repairSlot. When it is
        // occupied, its stack first moves to the last empty hotbar slot - a
        // hotbar<->hotbar mode-2 swap, a pure two-way exchange - and comes
        // back after the wear-back; the player is told about both moves.
        // v4.3.1: with NO empty hotbar slot anywhere the flow no longer
        // refuses - it swaps the armor DIRECTLY with the occupied staging
        // slot (the same number-key swap; vanilla relocates the occupier to
        // the first free inventory slot, or pure-swaps same-type armor).
        // The player manages their inventory space; nothing is ever refused
        // for a full hotbar and nothing relocates outside a known slot.
        int staging = cfg.repairSlotIndex;
        int fallback = -1;
        ItemView occupier = s.hotbar[staging];
        if (occupier.isPresent()) {
            for (int i = 8; i >= 0; i--) {
                if (i == staging) continue;
                if (!s.hotbar[i].isPresent()) {
                    if (cfg.exeMode && s.nativeAvailable && !hotbarKeyUsable(s, i)) {
                        continue; // empty, but the helper cannot press it
                    }
                    fallback = i;
                    break;
                }
            }
            if (fallback < 0) {
                // v4.3.1: no usable empty hotbar slot. The flow swaps the
                // armor DIRECTLY with the occupied staging slot instead of
                // refusing - the only hard stop is a staging slot bound to a
                // mouse button in exe mode (the helper cannot press it).
                if (cfg.exeMode && s.nativeAvailable && !hotbarKeyUsable(s, staging)) {
                    return "mouse bound slot";
                }
            }
        }
        if (test) {
            testActive = true;
            out.testLine("info", "TEST: holding the " + PIECE_NAMES[piece] + " ("
                    + s.armor[3 - piece].damage + "/" + s.armor[3 - piece].maxDamage
                    + " durability used, " + bestPct + "% left) - the [AR-TEST] verdict "
                    + "follows in a few seconds.");
        }
        startFlow(piece, staging, fallback, occupier.isPresent() ? occupier : null, s, out);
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
        if ("mouse bound slot".equals(reason))
            return "the repair hotbar slot has no keyboard key - rebind it in Options > Controls";
        return reason;
    }

    /** Chat color kind for a reason ("fail" red, "info" gray, "warn" yellow). */
    public static String reasonKind(String reason) {
        if ("nothing to repair".equals(reason) || "no damaged piece".equals(reason)) {
            return "info";
        }
        if ("mouse bound slot".equals(reason)) {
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
            if (ticks - nativeStartedAt > 2400) { // 120s hard cap: the flow's own
                // timeouts plus the v4.3.0 wear-back watch fit inside it
                out.cancelNativeFlow();
                reset("the native flow did not finish within 120s - dropped", out);
            }
            return;
        }

        // ---- v4.3.0: the wear-back watch runs no clicks - it only reads the
        // synced view, so it keeps watching while ANY screen (chest, chat) is
        // open. Only the restore clicks it may trigger afterwards are gated.
        // v4.4.0: the semi/full send phase is the same discipline - no clicks,
        // only the repair command; screens do not interrupt it.
        if (state == S_WATCH) {
            flowTicks++; // the watch deadline counts in flowTicks - keep it running
            stepWatch(s, out);
            return;
        }
        if (state == S_SEND) {
            flowTicks++;
            stepSend(s, out);
            return;
        }

        // ---- v4.3.0: the exe bottle drop runs on its own executor; the
        // brain only guards (same discipline as the repair flow's NATIVE)
        if (state == S_DROP) {
            if (ticks - dropStartedAt > 600) { // 30s: the op has its own timeouts
                out.cancelNativeDrop();
                reset("the bottle drop did not finish within 30s - dropped", out);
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
            case S_BOTTLE: stepBottle(s, out); break;
            case S_RELOCATE: stepRelocate(s, out); break;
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
        if (!pendingManual) {
            // v4.3.0: the automatic trigger - only in a fully idle brain
            requestAutoRepair(s, out);
            if (state == S_IDLE) {
                requestBottleDrop(s, out);
            }
            return;
        }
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

    // ---------------------------------------------------------- bottle drop

    /** The player must be this calm (ticks without attack/use/damage) before
     *  the bottle drop may touch the held slot. */
    public static final int COMBAT_CALM_TICKS = 40; // 2 s

    /**
     * v4.3.0: hold-and-drop ONE empty glass bottle from the hotbar - the
     * leftover of a drunk potion. Gated hard: idle brain, cooldown passed,
     * and the player CALM (no attacks, item uses or damage for
     * {@link #COMBAT_CALM_TICKS}) - the op swaps the held item and must
     * never fight spam clicking for the hand. Exe mode presses real keys
     * through the helper (with a clear screen); the packet path sends the
     * vanilla C09 + C07 the same way a real key press does. A failed
     * attempt quiets down for 5 s instead of retrying every tick.
     */
    private void requestBottleDrop(Snapshot s, Output out) {
        if (!cfg.dropEmptyBottles || s.bottleSlot < 0) return;
        if (ticks < cooldownUntil) return;
        if (!s.playerActive) return;
        if (s.ticksSinceCombat < COMBAT_CALM_TICKS) return;
        // a real drop-key press only acts in-game (vanilla runTick never
        // polls the drop key while a screen is open) - never drop from a GUI
        if (!s.screenClear) return;
        ItemView bottle = s.hotbar[s.bottleSlot];
        if (bottle == null || !bottle.isPresent()) return;
        bottleSlot = s.bottleSlot;
        bottleView = bottle;
        bottleHeldRestore = s.selectedHotbar;
        bottleHeldChanged = false;
        if (cfg.exeMode && s.nativeAvailable) {
            if (out.startNativeDrop(bottleSlot, bottleView, bottleHeldRestore, s)) {
                dropStartedAt = ticks;
                state = S_DROP;
                out.log("debug", "bottle drop: exe op started (slot " + (bottleSlot + 1)
                        + ", " + bottle + ")");
                return;
            }
            out.log("warn", "helper exe could not be started - falling back to the "
                    + "packet-mode bottle drop");
        }
        state = S_BOTTLE;
        step = 0;
        waitUntil = flowTicks;
        out.log("debug", "bottle drop: packet op started (slot " + (bottleSlot + 1)
                + ", " + bottle + ")");
    }

    /** Packet-mode bottle drop: verified select -> verified drop -> restore. */
    private void stepBottle(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        switch (step) {
            case 0: // re-verified at action time + select the bottle slot
                if (s.hotbar[bottleSlot] == null || !s.hotbar[bottleSlot].sameType(bottleView)) {
                    abortBottle(out, "the bottle is no longer in hotbar slot "
                            + (bottleSlot + 1));
                    return;
                }
                if (s.selectedHotbar != bottleSlot) {
                    out.setHeld(bottleSlot);
                    bottleHeldChanged = true;
                }
                step = 1;
                waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                return;
            case 1: // the held stack must BE the bottle, then one item is dropped
                if (s.selectedHotbar != bottleSlot
                        || s.hotbar[bottleSlot] == null
                        || !s.hotbar[bottleSlot].sameType(bottleView)) {
                    abortBottle(out, "the held item is not the bottle anymore");
                    return;
                }
                out.log("info", "drop: pressing the drop key once over the empty bottle in "
                        + "slot " + (bottleSlot + 1) + " [vanilla Q: C07 DROP_ITEM]");
                out.dropHeldItem();
                step = 2;
                waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                return;
            case 2: { // verify the count dropped, then restore the held slot
                ItemView now = s.hotbar[bottleSlot];
                int nowCount = now != null && now.isPresent() ? now.count : 0;
                if (nowCount >= bottleView.count) {
                    abortBottle(out, "the bottle count did not drop - nothing was lost");
                    return;
                }
                out.log("info", "drop confirmed: the bottle is gone from slot "
                        + (bottleSlot + 1));
                if (bottleHeldRestore >= 0 && bottleHeldRestore != bottleSlot
                        && s.selectedHotbar != bottleHeldRestore) {
                    out.setHeld(bottleHeldRestore);
                }
                finishBottle(out);
                return;
            }
            default:
                reset("bottle step overflow", out);
        }
    }

    private void finishBottle(Output out) {
        cooldownUntil = ticks + cfg.cooldownTicks;
        // v4.3.1: console only - the player watched the bottle drop; a chat
        // line for it is noise
        out.log("info", "bottle drop done: the empty bottle left hotbar slot "
                + (bottleSlot + 1));
        out.log("info", "=== bottle drop DONE (slot " + (bottleSlot + 1) + ") ===");
        bottleSlot = -1;
        bottleView = null;
        state = S_IDLE;
    }

    /** Quiet abort: no chat line (a missed bottle is harmless), 5 s backoff. */
    private void abortBottle(Output out, String reason) {
        out.log("warn", "bottle drop aborted: " + reason);
        if (bottleHeldChanged && bottleHeldRestore >= 0) {
            out.log("info", "bottle drop: restoring the held slot to " + bottleHeldRestore);
            out.setHeld(bottleHeldRestore);
        }
        cooldownUntil = ticks + 100;
        bottleSlot = -1;
        bottleView = null;
        state = S_IDLE;
    }

    private void startFlow(int armorIndex, int stagingSlot, int fallback,
                           ItemView displacedView, Snapshot s, Output out) {
        this.armorIndex = armorIndex;
        this.armorSlot = ARMOR_SLOTS[armorIndex];
        this.armorSnapshot = s.armor[3 - armorIndex];
        this.originalHeld = s.selectedHotbar;
        this.hotbarE = stagingSlot;
        this.displaced = displacedView;
        this.fallbackSlot = fallback;
        this.displacedMoved = false;
        // v4.3.1: an occupied staging slot with NO fallback slot means the
        // armor is swapped directly with the occupier (no relocation dance)
        this.occupiedSwap = displacedView != null && fallback < 0;
        this.displacedLandedSlot = -1;
        if (this.occupiedSwap) {
            // remember which slots already held the occupier's item id so
            // the post-swap scan can tell WHERE it actually went
            this.displacedBefore = new boolean[45];
            for (int slot = 5; slot <= 44; slot++) {
                ItemView v = s.slotView(slot);
                this.displacedBefore[slot] = v != null && v.isPresent()
                        && v.id == displacedView.id;
            }
        } else {
            this.displacedBefore = null;
        }
        this.stagedAtRestore = null;
        this.restoreFailed = false;
        this.watchStartDamage = 0;
        this.watchDeadline = 0;
        this.outcome = null;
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
        } else {
            // THE ONE pre-swap chat line (v4.3.1: the watch prompt is merged
            // into it - a full cycle now costs exactly two chat lines, the
            // hint and the outcome). WHAT will move WHERE, before anything
            // is clicked; "auto:" when the flow triggered itself.
            String moves;
            if (fallback >= 0) {
                moves = "hotbar slot " + (stagingSlot + 1) + " moves to slot "
                        + (fallback + 1) + " for a moment";
            } else if (occupiedSwap) {
                moves = "the " + describeItem(displaced) + " in slot " + (stagingSlot + 1)
                        + " moves to the first free inventory slot";
            } else {
                moves = "slot " + (stagingSlot + 1) + " is free";
            }
            out.chatLine("info", (autoRequested ? "auto: " : "") + PIECE_NAMES[armorIndex]
                    + " (" + pct(armorSnapshot) + "% left) - swapping it into hotbar slot "
                    + (stagingSlot + 1) + " (" + moves + ") - "
                    + (cfg.autoSend
                        ? "it is repaired there and goes back on automatically"
                        : "repair it there, it goes back on automatically"));
        }

        // ---- v3.0.0: external-exe mode ----------------------------------
        if (cfg.exeMode && s.nativeAvailable) {
            out.log("info", "=== repair flow start (EXE mode): " + PIECE_NAMES[armorIndex]
                    + " " + armorSnapshot.damage + "/" + armorSnapshot.maxDamage + " ("
                    + pct(armorSnapshot) + "% left): the external helper posts real keys, "
                    + "the vanilla client sends the packets ===");
            if (out.startNativeFlow(armorIndex, hotbarE, fallbackSlot, displaced, s)) {
                nativeStartedAt = ticks;
                state = S_NATIVE;
                return;
            }
            out.log("warn", "helper exe could not be started - falling back to PACKET mode "
                    + "for this flow (check the console for the reason)");
            out.log("warn", "helper exe unavailable - the packet fallback runs this flow");
        }

        out.log("info", "=== repair flow start: " + PIECE_NAMES[armorIndex] + " "
                + armorSnapshot.damage + "/" + armorSnapshot.maxDamage + " (" + pct(armorSnapshot)
                + "% left) ["
                + (cfg.guiAssist
                    ? "guiAssist on: the inventory screen opens for the swaps, like a player"
                    : "guiAssist OFF: headless clicks, no inventory screen") + "] ===");
        dumpInventory(s, out);

        out.log("info", "plan: "
                + (fallback >= 0
                    ? "move the stack in hotbar " + stagingSlot + " to hotbar " + fallback
                        + " (hotbar<->hotbar swap), then "
                    : occupiedSwap
                        ? "swap the armor DIRECTLY with the occupied hotbar " + stagingSlot
                            + " (vanilla relocates its stack to the first free slot), then "
                        : "")
                + "swap " + PIECE_NAMES[armorIndex] + " (container slot "
                + armorSlot + ") with hotbar slot " + stagingSlot + "; held slot "
                + originalHeld + " is restored at the end");
        if (fallback >= 0) {
            state = S_RELOCATE;
        } else {
            state = S_MOVE;
        }
        step = 0;
        waitUntil = flowTicks;
    }

    private static boolean hotbarKeyUsable(Snapshot s, int i) {
        return s.hotbarKeyUsable == null || s.hotbarKeyUsable[i];
    }

    /** Short human name for an ItemView in the chat/log lines ("3x item 52"). */
    private static String describeItem(ItemView v) {
        if (v == null || !v.isPresent()) return "stack";
        return v.count + "x item " + v.id;
    }

    /**
     * v4.3.1: where did a tracked stack land? Scans the hotbar first, then
     * the main inventory, then the armor slots, and returns the first
     * container slot holding the target item id. When {@code skipBefore} is
     * given, slots that already held that id before the swap are skipped (so
     * the scan finds the NEW location); pass null to accept any slot. Best
     * effort, for the announcement / tracking lines only.
     */
    private int locateStack(Snapshot s, ItemView target, boolean[] skipBefore) {
        if (target == null || !target.isPresent()) return -1;
        for (int i = 0; i < 9; i++) {
            if (skipBefore != null && skipBefore[36 + i]) continue;
            ItemView v = s.hotbar[i];
            if (v != null && v.isPresent() && v.id == target.id) return 36 + i;
        }
        for (int m = 0; m < 27; m++) {
            if (skipBefore != null && skipBefore[9 + m]) continue;
            ItemView v = s.main[m];
            if (v != null && v.isPresent() && v.id == target.id) return 9 + m;
        }
        for (int a = 0; a < 4; a++) {
            int slot = 5 + a;
            if (skipBefore != null && skipBefore[slot]) continue;
            ItemView v = s.armor[3 - a];
            if (v != null && v.isPresent() && v.id == target.id) return slot;
        }
        return -1;
    }

    /** Where the displaced staging-slot occupier went after the swap. */
    private int locateDisplaced(Snapshot s) {
        return locateStack(s, displaced, displacedBefore);
    }

    /** Where the repaired piece itself is now (failed-restoration tracking). */
    private int locatePiece(Snapshot s) {
        return locateStack(s, armorSnapshot, null);
    }

    /** Human location for a container slot id ("hotbar slot 4", "main inventory"). */
    private static String slotName(int containerSlot) {
        if (containerSlot >= 36 && containerSlot <= 44) {
            return "hotbar slot " + (containerSlot - 36 + 1);
        }
        if (containerSlot >= 9 && containerSlot <= 35) {
            return "main inventory (row " + ((containerSlot - 9) / 9 + 1) + ", column "
                    + ((containerSlot - 9) % 9 + 1) + ")";
        }
        if (containerSlot >= 5 && containerSlot <= 8) {
            return "your body (armor slot)";
        }
        return "slot " + containerSlot;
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

    // -------------------------------------------------------------- relocate

    /**
     * v4.3.0: the configured staging slot was occupied - move its stack to
     * the fallback hotbar slot first (a hotbar<->hotbar mode-2 swap, a pure
     * two-way exchange; the vanilla relocation jump can never happen here
     * because BOTH sides of the click are known hotbar slots).
     */
    private void stepRelocate(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        switch (step) {
            case 0:
                // re-checked at click time: the world can change between the
                // flow's snapshot and this click (a pickup, the player moving
                // things in their own inventory screen)
                if (s.hotbar[hotbarE] == null || !s.hotbar[hotbarE].sameType(displaced)) {
                    // the occupier left on its own - nothing to relocate
                    out.log("info", "the stack in hotbar slot " + (hotbarE + 1)
                            + " moved away on its own - going straight to the armor swap");
                    displaced = null;
                    fallbackSlot = -1;
                    state = S_MOVE;
                    step = 0;
                    waitUntil = flowTicks;
                    return;
                }
                if (s.hotbar[fallbackSlot].isPresent()) {
                    fail(out, "the fallback hotbar slot " + (fallbackSlot + 1)
                            + " is no longer empty (picked something up?) - nothing was "
                            + "clicked, nothing was moved");
                    return;
                }
                if (!ensureScreen(s, out)) return;
                out.log("info", "click: swap hotbar " + hotbarE + " (the " + displaced
                        + ") with hotbar " + fallbackSlot
                        + " [player-style number-key swap, hotbar<->hotbar]");
                out.clickSwap(36 + hotbarE, fallbackSlot);
                step = 1;
                waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                return;
            case 1:
                ItemView inStaging = s.hotbar[hotbarE];
                ItemView inFallback = s.hotbar[fallbackSlot];
                if ((inStaging == null || !inStaging.isPresent())
                        && inFallback.sameType(displaced)) {
                    displacedMoved = true;
                    out.log("info", "relocation confirmed: the " + displaced
                            + " is now in hotbar " + fallbackSlot + ", hotbar " + hotbarE
                            + " is free for the " + PIECE_NAMES[armorIndex]);
                    state = S_MOVE;
                    step = 0;
                    waitUntil = flowTicks;
                    return;
                }
                if (inStaging != null && inStaging.sameType(displaced)
                        && (inFallback == null || !inFallback.isPresent())) {
                    // view still shows the original state - the swap was rejected
                    if (retriesLeft-- > 0) {
                        out.log("debug", "relocation swap not visible yet (sync lag?), waiting longer");
                        waitUntil = flowTicks + delay(cfg.verifyDelayTicks);
                        return;
                    }
                    fail(out, "the server did not apply the relocation swap (rejected/undone "
                            + "by the server" + lastRejectHint + ") - aborting; nothing else was moved"
                            + swapFailHint());
                    return;
                }
                fail(out, "unexpected inventory state after the relocation swap: hotbar["
                        + hotbarE + "]=" + inStaging + " hotbar[" + fallbackSlot + "]=" + inFallback
                        + " - aborting, will try to undo");
                return;
            default:
                reset("relocate step overflow", out);
        }
    }

    // ----------------------------------------------------------------- watch

    /**
     * v4.3.0: the piece is HELD in the staging slot and the player repairs
     * it with their macro key (default TAB) or chat. This step only READS
     * the synced view - no clicks, no packets. The moment the damage drops
     * below the value recorded at the hold, the piece is swapped back into
     * its armor slot (S_RESTORE) and the held item is restored. When the
     * watch times out, the piece is re-equipped UNREPAIRED with a clear
     * warning (configurable) - the flow never leaves the player armorless
     * and never claims a repair that did not happen.
     */
    private void stepWatch(Snapshot s, Output out) {
        ItemView stage = s.hotbar[hotbarE];
        if (stage == null || !stage.isPresent() || !stage.sameType(armorSnapshot)) {
            // the piece left the staging slot - the player acted themselves
            if (s.slotView(armorSlot).sameType(armorSnapshot)) {
                outcome = "player";
                out.log("info", "the " + PIECE_NAMES[armorIndex] + " was re-equipped by the "
                        + "player during the watch - the flow ends here, nothing else is clicked");
            } else {
                outcome = "gone";
                armorMoved = false; // nothing to undo
                out.log("warn", "the " + PIECE_NAMES[armorIndex] + " left hotbar slot "
                        + (hotbarE + 1) + " and is not back on the body - the flow gives up "
                        + "without touching anything");
            }
            finish(out, s);
            return;
        }
        if (stage.maxDamage > 0 && stage.damage < watchStartDamage) {
            outcome = "repaired";
            out.log("info", "repair detected: damage " + watchStartDamage + " -> "
                    + stage.damage + "/" + stage.maxDamage + " - re-equipping the "
                    + PIECE_NAMES[armorIndex]);
            state = S_RESTORE;
            step = 0;
            waitUntil = flowTicks + delay(cfg.settleTicks);
            return;
        }
        if (flowTicks >= watchDeadline) {
            if (cfg.wearBackOnTimeout) {
                outcome = "timeout";
                out.log("warn", "no repair detected within " + cfg.repairWaitTicks
                        + " ticks - re-equipping the " + PIECE_NAMES[armorIndex]
                        + " UNREPAIRED (" + pct(stage) + "% left)");
                state = S_RESTORE;
                step = 0;
                waitUntil = flowTicks + delay(cfg.settleTicks);
                return;
            }
            outcome = null; // keep holding it - the v4.2.2 behaviour
            out.log("info", "no repair detected within " + cfg.repairWaitTicks
                    + " ticks - the " + PIECE_NAMES[armorIndex] + " stays held in slot "
                    + (hotbarE + 1) + " (wearBackOnTimeout=false)");
            finish(out, s);
            return;
        }
    }

    private void stepMove(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        // the one inviolable rule, re-checked at click time: a pickup can
        // fill the staging slot between selection and this click, and a
        // mode-2 swap with a non-empty slot relocates the displaced item
        // (the v1.x sword jump). v4.3.1: the occupied staging swap EXPECTS
        // the occupier - only a DIFFERENT stack there aborts.
        if (s.hotbar[hotbarE].isPresent()) {
            if (!occupiedSwap || displaced == null
                    || !s.hotbar[hotbarE].sameType(displaced)) {
                fail(out, "hotbar slot " + (hotbarE + 1) + " holds an unexpected stack "
                        + "(picked something up?) - nothing was clicked, nothing was moved");
                return;
            }
        } else if (occupiedSwap) {
            // the occupier left on its own - the staging slot is free, swap
            // straight into it (nothing to displace anymore)
            out.log("info", "the stack in hotbar slot " + (hotbarE + 1)
                    + " moved away on its own - swapping into the free slot");
            displaced = null;
            occupiedSwap = false;
            displacedBefore = null;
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
                // v4.3.1: the occupied staging swap displaced its occupier
                // through vanilla's addItemStackToInventory - find WHERE it
                // landed so the outcome line can tell the player
                if (occupiedSwap && displaced != null) {
                    displacedLandedSlot = locateDisplaced(s);
                    out.log("info", "the " + describeItem(displaced) + " from hotbar slot "
                            + (hotbarE + 1) + (displacedLandedSlot >= 0
                                ? " landed in " + slotName(displacedLandedSlot)
                                : " was relocated by vanilla (merged or moved - check the"
                                    + " inventory)"));
                }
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
                // v4.3.0: the piece is HELD. The flow WATCHES the synced
                // durability from here: in manual mode the player's macro key
                // repair shows up as the damage dropping; in semi/full mode
                // the flow sends the repair command itself first (S_SEND)
                // and then watches. Tests end at the hold - the v4.2.2
                // hold-only contract. (The prompt is part of the pre-swap
                // hint since v4.3.1.)
                if (cfg.autoWearBack && !testActive) {
                    watchStartDamage = s.hotbar[hotbarE] != null
                            && s.hotbar[hotbarE].isPresent() ? s.hotbar[hotbarE].damage : 0;
                    watchDeadline = flowTicks + cfg.repairWaitTicks;
                    outcome = null;
                    if (cfg.autoSend) {
                        state = S_SEND;
                        step = 0;
                        waitUntil = flowTicks + delay(cfg.settleTicks);
                    } else {
                        state = S_WATCH;
                        step = 0;
                    }
                    return;
                }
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

    // ----------------------------------------------------------------- send

    /**
     * v4.4.0: the gap between the two repair-command sends (0.75 s). The
     * first send can land as the ghost-item no-op the 4.2.1 failure taught
     * us about (the server has not caught up with the held-item change
     * yet); the second one - sent after the gap, against the settled sync -
     * repairs. When the first send DID repair the piece (the damage drops
     * during the gap) the second send is skipped.
     */
    private static final int SEND_GAP_TICKS = 15;

    /**
     * v4.4.0 SEMI/FULL modes, packet path: the flow sends the configured
     * repair command TWICE through the exact chat-Enter mirror
     * ({@code Output.sendChat} - the same packet a typed line or a macro
     * key press produces), then hands over to the wear-back watch. The
     * piece must still be held in the staging slot at every send.
     */
    private void stepSend(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        switch (step) {
            case 0: // the piece must still be staged, then send #1
                if (!stagedPieceIntact(s)) {
                    pieceLeftDuringSend(s, out);
                    return;
                }
                out.log("info", "sending the repair command (1/2): " + cfg.command);
                out.sendChat(cfg.command);
                step = 1;
                waitUntil = flowTicks + delay(SEND_GAP_TICKS);
                return;
            case 1: // the gap: when send #1 already repaired it, skip send #2
                ItemView stage = s.hotbar[hotbarE];
                if (!stagedPieceIntact(s)) {
                    pieceLeftDuringSend(s, out);
                    return;
                }
                if (stage.damage < watchStartDamage) {
                    out.log("info", "the repair landed after the first send (damage "
                            + watchStartDamage + " -> " + stage.damage + ") - the second "
                            + "send is not needed");
                    outcome = "repaired";
                    state = S_RESTORE;
                    step = 0;
                    waitUntil = flowTicks + delay(cfg.settleTicks);
                    return;
                }
                out.log("info", "sending the repair command (2/2): " + cfg.command);
                out.sendChat(cfg.command);
                watchDeadline = flowTicks + cfg.repairWaitTicks;
                state = S_WATCH;
                step = 0;
                waitUntil = flowTicks;
                return;
            default:
                reset("send step overflow", out);
        }
    }

    /** True while the staged piece still sits in the staging slot. */
    private boolean stagedPieceIntact(Snapshot s) {
        ItemView stage = s.hotbar[hotbarE];
        return stage != null && stage.isPresent() && stage.sameType(armorSnapshot);
    }

    /** The staged piece left during the send phase - same handling as the watch. */
    private void pieceLeftDuringSend(Snapshot s, Output out) {
        if (s.slotView(armorSlot).sameType(armorSnapshot)) {
            outcome = "player";
            out.log("info", "the " + PIECE_NAMES[armorIndex] + " was re-equipped by the "
                    + "player during the send phase - the flow ends here, nothing else "
                    + "is clicked or sent");
        } else {
            outcome = "gone";
            armorMoved = false; // nothing to undo
            out.log("warn", "the " + PIECE_NAMES[armorIndex] + " left hotbar slot "
                    + (hotbarE + 1) + " during the send phase - the flow gives up "
                    + "without touching anything");
        }
        finish(out, s);
    }

    // --------------------------------------------------------------- restore

    private void stepRestore(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        switch (step) {
            case 0: // armor back into its armor slot
                if (!armorMoved) { step = 2; return; }
                // v4.3.1: remember what EXACTLY sits in the staging slot at
                // restore time - the verification in step 1 compares against
                // this stack ("attempted" vs "confirmed successful")
                if (stagedAtRestore == null) {
                    ItemView stageNow = s.hotbar[hotbarE];
                    stagedAtRestore = stageNow != null && stageNow.isPresent()
                            && stageNow.sameType(armorSnapshot) ? stageNow : null;
                }
                // same rule for the restore click: the armor slot must still
                // be empty or already hold the piece / a same-type spare (the
                // swap exchanges them) - a foreign stack there would be
                // displaced by the click
                if (s.slotView(armorSlot).isPresent()
                        && !s.slotView(armorSlot).sameType(armorSnapshot)) {
                    fail(out, "the armor slot " + armorSlot + " is occupied again - nothing "
                            + "was clicked; the " + PIECE_NAMES[armorIndex] + " is still in "
                            + "hotbar slot " + (hotbarE + 1));
                    return;
                }
                if (s.slotView(armorSlot).isPresent()
                        && s.slotView(armorSlot).sameStack(s.hotbar[hotbarE])) {
                    // identical stacks on both sides: the exchange is a
                    // fungible no-op (and re-clicking could never verify) -
                    // the piece IS on the body as far as anyone can tell
                    out.log("info", "the body already holds an identical "
                            + PIECE_NAMES[armorIndex] + " - nothing to swap, the piece "
                            + "counts as restored");
                    armorMoved = false;
                    step = displaced != null && displacedMoved ? 2 : 4;
                    waitUntil = flowTicks;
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
                // v4.3.1 THE RESTORATION VERIFICATION - never assume the
                // click worked: the operation is only CONFIRMED when BOTH
                // hold (a reasonable verify delay has passed, then the
                // synced view is the judge):
                //   1. the repaired armor is at its destination (armor slot)
                //   2. the repair slot no longer holds it (empty, or holds
                //      whatever the swap brought back)
                ItemView inArmor = s.slotView(armorSlot);
                ItemView inStage = s.hotbar[hotbarE];
                boolean bodyHasPiece = inArmor.isPresent() && inArmor.sameType(armorSnapshot);
                boolean stageStillHoldsPiece = stagedAtRestore != null && inStage != null
                        && inStage.isPresent() && inStage.sameStack(stagedAtRestore);
                if (bodyHasPiece && !stageStillHoldsPiece) {
                    out.log("info", "re-equipped (VERIFIED): " + PIECE_NAMES[armorIndex]
                            + " back in armor slot " + armorSlot + ", damage " + inArmor.damage
                            + "/" + inArmor.maxDamage + "; hotbar slot " + (hotbarE + 1)
                            + (inStage.isPresent() ? " now holds the exchanged stack"
                                : " is empty"));
                    armorMoved = false;
                    closeOurScreen(s, out); // the armor click was the last one that needed the screen
                    step = displaced != null && displacedMoved ? 2 : 4;
                    waitUntil = flowTicks;
                    return;
                }
                if (bodyHasPiece && stageStillHoldsPiece
                        && stagedAtRestore != null && inArmor.sameStack(stagedAtRestore)) {
                    // BOTH slots hold identical stacks: the exchange happened
                    // between two fungible stacks and cannot be told apart -
                    // the piece counts as on the body, never re-click
                    out.log("info", "the body and hotbar slot " + (hotbarE + 1)
                            + " hold identical stacks - the " + PIECE_NAMES[armorIndex]
                            + " counts as restored");
                    armorMoved = false;
                    closeOurScreen(s, out);
                    step = displaced != null && displacedMoved ? 2 : 4;
                    waitUntil = flowTicks;
                    return;
                }
                if (!bodyHasPiece && stageStillHoldsPiece) {
                    // the view still shows the original state - the swap was
                    // rejected/undone by the server
                    if (retriesLeft-- > 0) {
                        out.log("warn", "the " + PIECE_NAMES[armorIndex] + " is still in "
                                + "hotbar slot " + (hotbarE + 1) + " - the restore swap did "
                                + "not land, re-sending it once");
                        out.clickSwap(armorSlot, hotbarE);
                        waitUntil = flowTicks + delay(cfg.verifyDelayTicks);
                        return;
                    }
                    // v4.3.1: FAILED RESTORATION, tracked - the piece stays
                    // exactly where it is and the outcome line will say so
                    restoreFailed = true;
                    out.log("error", "RESTORATION FAILED - the " + PIECE_NAMES[armorIndex]
                            + " is still sitting in hotbar slot " + (hotbarE + 1)
                            + " after 3 swap attempts (the server refused/undid them)"
                            + swapFailHint());
                    step = 2;
                    return;
                }
                // v4.3.1: the piece is neither on the body nor still in the
                // staging slot - keep track of it wherever it is, never
                // silently lose it
                restoreFailed = true;
                int found = locatePiece(s);
                out.log("error", "RESTORATION FAILED - the " + PIECE_NAMES[armorIndex]
                        + " is no longer in hotbar slot " + (hotbarE + 1) + " and did not "
                        + "land in armor slot " + armorSlot
                        + (found >= 0 ? " - it is now in " + slotName(found)
                            : " - check your inventory"));
                step = 2;
                return;
            }
            case 2: // v4.3.0: return the staging slot's displaced stack (it is in fallbackSlot)
                if (displaced == null || !displacedMoved) { step = 4; return; }
                if (s.hotbar[hotbarE].isPresent()) {
                    // the staging slot filled again (a pickup) - relocating into
                    // it would displace that stack; leave the displaced stack in
                    // the fallback slot and tell the player where it is
                    out.log("warn", "hotbar slot " + (hotbarE + 1) + " filled again - the "
                            + displaced + " stays in hotbar slot " + (fallbackSlot + 1));
                    chatDisplacedLeft = true;
                    step = 4;
                    return;
                }
                if (!ensureScreen(s, out)) return;
                out.log("info", "click: swap hotbar " + fallbackSlot + " (the " + displaced
                        + ") back into hotbar " + hotbarE + " [player-style number-key swap]");
                out.clickSwap(36 + fallbackSlot, hotbarE);
                step = 3;
                waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                return;
            case 3:
                ItemView backInStaging = s.hotbar[hotbarE];
                ItemView fallbackNow = s.hotbar[fallbackSlot];
                if (backInStaging != null && backInStaging.sameType(displaced)
                        && (fallbackNow == null || !fallbackNow.isPresent())) {
                    displacedMoved = false;
                    out.log("info", "hotbar layout restored: the " + displaced + " is back in slot "
                            + (hotbarE + 1));
                    closeOurScreen(s, out);
                    step = 4;
                    waitUntil = flowTicks;
                    return;
                }
                if (retriesLeft-- > 0) {
                    out.log("warn", "the " + displaced + " is not back in slot " + (hotbarE + 1)
                            + " yet - re-sending the swap once");
                    out.clickSwap(36 + fallbackSlot, hotbarE);
                    waitUntil = flowTicks + delay(cfg.verifyDelayTicks);
                    return;
                }
                out.log("error", "COULD NOT PUT THE " + displaced + " BACK into hotbar slot "
                        + (hotbarE + 1) + " - it is still in hotbar slot " + (fallbackSlot + 1)
                        + ". Move it back by hand.");
                chatDisplacedLeft = true;
                closeOurScreen(s, out);
                step = 4;
                waitUntil = flowTicks;
                return;
            case 4: // final held slot: back to the pre-flow held item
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
        // v4.3.1: THE TRUTH CHECK - the outcome wording is derived from the
        // synced inventory state, never from what the flow attempted. The
        // mod must never claim "back on your body" while the piece is still
        // sitting in the repair slot.
        boolean onBody = s.slotView(armorSlot).isPresent()
                && s.slotView(armorSlot).sameType(armorSnapshot);
        boolean wasAuto = autoRequested;
        if (autoRequested && (!"repaired".equals(outcome) || !onBody)) {
            // an automatic flow that did not CONFIRM a repaired re-equip
            // backs off - the player must not get a swap/hold/timeout loop
            // mid-fight (a failed restoration counts as unconfirmed)
            autoRetryUntil = ticks + cfg.autoRetryTicks;
        }
        autoRequested = false;
        if (testActive) {
            finishTest(out, dur);
            return;
        }
        ItemView pieceNow = s.slotView(armorSlot).sameType(armorSnapshot)
                ? s.slotView(armorSlot)
                : (s.hotbar[hotbarE] != null && s.hotbar[hotbarE].isPresent()
                    ? s.hotbar[hotbarE] : armorSnapshot);
        // v4.3.1: where the displaced occupier ended up (occupied staging
        // swap) - appended to the outcome line so nothing is ever lost track
        // of. Same-type pieces (a spare swapped in and back out) name the
        // staging slot explicitly.
        String displacedNote = "";
        if (occupiedSwap && displaced != null && !rollback) {
            if (displaced.sameType(armorSnapshot)) {
                // a same-type spare pure-swapped with the piece: on the body
                // while the piece is held (hold end), back in the staging
                // slot once the wear-back exchanged them again
                displacedNote = outcome == null
                        ? " - the " + describeItem(displaced) + " from slot "
                            + (hotbarE + 1) + " is on your body in its place"
                        : " - your other " + describeItem(displaced) + " is back in "
                            + "hotbar slot " + (hotbarE + 1);
            } else {
                int landed = locateDisplaced(s);
                displacedNote = landed >= 0
                        ? " - your " + describeItem(displaced) + " is now in " + slotName(landed)
                        : " - your " + describeItem(displaced)
                            + " moved to the free inventory space (check the inventory)";
            }
        }
        if (rollback) {
            out.chatLine("fail", "Repair failed (" + PIECE_NAMES[armorIndex] + "): "
                    + failReason + " - inventory restored");
            out.log("warn", "=== repair FAILED for the " + PIECE_NAMES[armorIndex] + " after "
                    + dur + " ticks: " + failReason
                    + " - inventory restored ===");
        } else if ("repaired".equals(outcome) && !onBody) {
            // THE RULE: a restoration that did not happen is a failure - the
            // piece is still in the repair slot (or somewhere else) and the
            // player is told exactly where, never a success line
            out.chatLine("fail", "restoration FAILED - the " + PIECE_NAMES[armorIndex]
                    + " is NOT back on your body" + (restoreFailed
                        ? " (it is still in hotbar slot " + (hotbarE + 1) + ")"
                        : "") + " - put it back by hand");
            out.log("warn", "=== repair DONE but the RESTORATION FAILED after " + dur
                    + " ticks: the " + PIECE_NAMES[armorIndex] + " is "
                    + (s.hotbar[hotbarE] != null && s.hotbar[hotbarE].isPresent()
                        ? "still in hotbar slot " + (hotbarE + 1)
                        : "no longer in the staging slot (locate it in the log above)")
                    + " ===");
        } else if ("repaired".equals(outcome)) {
            out.chatLine("success", PIECE_NAMES[armorIndex] + " repaired ("
                    + pct(pieceNow) + "% left) - back on your body" + displacedNote);
            out.log("info", "=== repair DONE: " + PIECE_NAMES[armorIndex] + " repaired and "
                    + "re-equipped after " + dur + " ticks ("
                    + String.format("%.1f", dur / 20.0) + "s) ===");
        } else if ("timeout".equals(outcome) && !onBody) {
            // the timeout re-equip ALSO failed to apply - same failure rule
            out.chatLine("fail", "restoration FAILED - the " + PIECE_NAMES[armorIndex]
                    + " is NOT back on your body (it is still in hotbar slot "
                    + (hotbarE + 1) + ") - put it back by hand");
            out.log("warn", "=== repair TIMED OUT and the re-equip did not apply after "
                    + dur + " ticks: the " + PIECE_NAMES[armorIndex]
                    + " is still in hotbar slot " + (hotbarE + 1) + " ===");
        } else if ("timeout".equals(outcome)) {
            out.chatLine("warn", "no repair detected - " + PIECE_NAMES[armorIndex]
                    + " re-equipped UNREPAIRED (" + pct(pieceNow) + "% left) - press the "
                    + "repair key to try again" + displacedNote);
            out.log("warn", "=== repair TIMED OUT: " + PIECE_NAMES[armorIndex]
                    + " re-equipped unrepaired after " + dur + " ticks ===");
        } else if ("player".equals(outcome)) {
            // v4.3.1: the player did it themselves - they know; console only
            out.log("info", "=== flow DONE: the player re-equipped the "
                    + PIECE_NAMES[armorIndex] + " during the watch (" + dur + " ticks) ===");
        } else if ("gone".equals(outcome)) {
            out.chatLine("warn", "the " + PIECE_NAMES[armorIndex] + " left hotbar slot "
                    + (hotbarE + 1) + " - check your inventory");
            out.log("warn", "=== flow ENDED: the " + PIECE_NAMES[armorIndex]
                    + " left the staging slot during the watch ===");
        } else {
            // outcome == null: the hold itself is the end (autoWearBack off,
            // or a timed-out watch with wearBackOnTimeout=false)
            out.chatLine("success", PIECE_NAMES[armorIndex] + " is HELD in your hand (hotbar slot "
                    + (hotbarE + 1) + ") - repair it now (macro key or chat) and re-equip it"
                    + " when you are done" + displacedNote);
            out.log("info", "=== hold DONE: " + PIECE_NAMES[armorIndex] + " is held in hotbar slot "
                    + (hotbarE + 1) + " after " + dur + " ticks ("
                    + String.format("%.1f", dur / 20.0)
                    + "s); no command was sent - the player repairs and re-equips ===");
        }
        if (chatDisplacedLeft) {
            chatDisplacedLeft = false;
            if (displaced != null) {
                out.chatLine("warn", "the " + describeItem(displaced) + " is still in hotbar slot "
                        + (fallbackSlot + 1) + " - put it back or swap it where you want it");
            }
        }
        if (wasAuto && (!"repaired".equals(outcome) || !onBody)) {
            // logged, not chatted - the backoff is internal bookkeeping
            out.log("info", "auto flow without a confirmed repaired re-equip - next "
                    + "automatic attempt in " + cfg.autoRetryTicks + " ticks");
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
        if (autoRequested && (!r.success || r.warn)) {
            // an automatic flow without a CONFIRMED repair backs off - the
            // player must not get a swap/hold/timeout loop mid-fight
            autoRetryUntil = ticks + cfg.autoRetryTicks;
        }
        autoRequested = false;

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
            // v4.3.1 THE EXE-SIDE TRUTH CHECK: the flow says the piece was
            // re-equipped (worn=true) - VERIFY against the fresh synced
            // snapshot before echoing any "back on your body" line. A wear-
            // back that did not land is reported as the failure it is, with
            // the item's actual location.
            boolean wornClaim = r.worn;
            boolean onBody = false;
            boolean stillInStage = false;
            if (wornClaim) {
                ItemView wornNow = s != null ? s.slotView(ARMOR_SLOTS[armorIndex]) : null;
                onBody = wornNow != null && wornNow.isPresent()
                        && wornNow.sameType(armorSnapshot);
                ItemView stageNow = s != null && hotbarE >= 0 && hotbarE <= 8
                        ? s.hotbar[hotbarE] : null;
                stillInStage = stageNow != null && stageNow.isPresent()
                        && stageNow.sameType(armorSnapshot);
            }
            if (wornClaim && !onBody && stillInStage) {
                out.chatLine("fail", "restoration FAILED - the " + PIECE_NAMES[armorIndex]
                        + " is NOT back on your body (it is still in hotbar slot "
                        + (hotbarE + 1) + ") - put it back by hand");
                out.log("warn", "=== exe flow claimed a re-equip but the " + PIECE_NAMES[armorIndex]
                        + " is still in hotbar slot " + (hotbarE + 1)
                        + " after " + dur + " ticks - reported as a failed restoration ===");
                state = S_IDLE;
                return;
            }
            // v4.3.0: the note IS the outcome line (hold-only, repaired and
            // re-equipped, or re-equipped unrepaired) - the flow words it,
            // the brain picks the color and appends the displaced-occupier
            // location (occupied staging swap)
            String note = r.note != null ? r.note : PIECE_NAMES[armorIndex]
                    + " is HELD in your hand (hotbar slot " + (hotbarE + 1) + ")";
            String displacedNote = exeDisplacedNote(s, wornClaim && onBody);
            if (wornClaim && !onBody && !stillInStage) {
                // the flow says worn but the piece is neither on the body nor
                // in the staging slot - the honest line is a warning
                out.chatLine("warn", note + " - but the " + PIECE_NAMES[armorIndex]
                        + " is not where it should be; check your inventory");
                out.log("warn", "=== exe flow claimed a re-equip but the " + PIECE_NAMES[armorIndex]
                        + " is neither equipped nor in hotbar slot " + (hotbarE + 1)
                        + " after " + dur + " ticks ===");
            } else if (r.note != null && r.note.startsWith("WARN:")) {
                out.chatLine("warn", r.note.substring(5).trim() + displacedNote);
            } else {
                out.chatLine("success", note + displacedNote);
            }
            out.log("info", "=== exe flow DONE: " + r.note + " (flow " + dur + " ticks) ===");
        }

        state = S_IDLE;
    }

    /**
     * v4.3.1: the "where did your item go" note for an exe-mode occupied
     * staging swap, computed from the fresh snapshot the host passed in.
     * Worn=true means the full cycle ran (the occupier ended up back in the
     * staging slot when it is a same-type piece); otherwise the hold is the
     * end (a same-type occupier is on the body in the piece's place).
     */
    private String exeDisplacedNote(Snapshot s, boolean worn) {
        if (!occupiedSwap || displaced == null || s == null) return "";
        if (displaced.sameType(armorSnapshot)) {
            return worn
                    ? " - your other " + describeItem(displaced) + " is back in hotbar slot "
                        + (hotbarE + 1)
                    : " - the " + describeItem(displaced) + " from slot " + (hotbarE + 1)
                        + " is on your body in its place";
        }
        int landed = locateDisplaced(s);
        return landed >= 0
                ? " - your " + describeItem(displaced) + " is now in " + slotName(landed)
                : " - your " + describeItem(displaced)
                    + " moved to the free inventory space (check the inventory)";
    }

    /**
     * v4.3.0: apply the outcome of an external-exe bottle drop. Called by
     * the host on the CLIENT thread (the drop finished on its executor).
     */
    public void applyNativeDropResult(NativeResult r, Snapshot s, Output out) {
        if (state != S_DROP || r == null) {
            return; // stale result (the op was already cancelled/reset)
        }
        if (r.success) {
            // v4.3.1: console only - the drop itself is visible in game
            out.log("info", "=== exe bottle drop DONE: " + r.note + " ===");
        } else {
            out.log("warn", "=== exe bottle drop FAILED: " + r.failReason + " ===");
            if (r.note != null && r.note.startsWith("MANUAL")) {
                out.chatLine("warn", r.note);
            } else {
                // v4.3.1: console only - a bottle that stayed is harmless
                out.log("warn", "exe bottle drop failed - the empty bottle stays in slot "
                        + (bottleSlot + 1));
            }
        }
        cooldownUntil = ticks + cfg.cooldownTicks;
        bottleSlot = -1;
        bottleView = null;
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
        if (autoRequested) {
            // an aborted automatic flow backs off like a timed-out one
            autoRetryUntil = ticks + cfg.autoRetryTicks;
            autoRequested = false;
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
