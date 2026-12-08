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
 * v4.3.1 RESTORATION VERIFICATION (reliability):
 * the wear-back is only CONFIRMED when the synced view shows BOTH sides -
 * the repaired piece at its destination (armor slot) AND the staging slot
 * no longer holding it - and finish() derives the outcome wording from the
 * same state: a restoration that did not land is reported as a FAILURE that
 * names the slot the piece still sits in, never a success line. The
 * chat budget is two lines per cycle: the pre-swap hint (now including the
 * "repair it there, it goes back on automatically" prompt) and the outcome;
 * everything else - the bottle drop, the exe fallback, the player's own
 * re-equip, auto-trigger bookkeeping - lives in the log/console only.
 *
 * v4.4.2 THE FLOW NEVER MOVES AN EXISTING HOTBAR ITEM (and is faster): the
 * v4.3.0/v4.3.1 relocation machinery is GONE - no fallback slot, no
 * occupied-staging swap. The staging slot is the configured repairSlot
 * (default 3) while it is EMPTY; when it holds an item, the LAST free
 * pressable hotbar slot stages instead and the occupant never moves - the
 * player's sword stays in the slot it is in, before and after the flow.
 * With no free hotbar slot at all the request is refused BEFORE anything
 * is clicked ("full hotbar"). This also removes the two extra inventory
 * open/close cycles the relocation cost (one at the start, one after the
 * wear-back): an occupied repair slot now runs exactly as fast as a free
 * one. The 4.3.1 direct-swap displacement (vanilla's addItemStackToInventory
 * relocation jump) went with it - that WAS the "my item moved" bug.
 *
 * v4.5.0 MANUAL-MODE PROFILING (config "manualProfile", /armorrepair
 * profile on|off|reset): in MANUAL mode the flow RECORDS how the player
 * repairs - the delay between the hold and their macro-key press (or their
 * typed command), sample after sample - and, when the option is ON, REPLAYS
 * that learned press on the next flow: the same command after the learned
 * delay (median of the last 8 samples, clamped; the second send after the
 * send gap catches the ghost-item race, like semi mode). Learning NEVER
 * stops: with the option OFF nothing is replayed, but every manual repair
 * still lands in the profile (config/armorrepair-profile.cfg, survives
 * restarts), so turning it on later starts from data it already has.
 *
 * v4.5.0 THE RECOVERY SWEEP (the intense-PvP edge cases): when a flow ends
 * without the piece back on the body (the server dropped the wear-back
 * clicks mid-fight, a death reset the flow, ...) the piece is ENQUEUED for
 * recovery - whenever the brain is idle, the container is clickable and the
 * piece still sits in its staging slot with its armor slot empty, the same
 * verified swap re-equips it (bounded retries, one piece at a time, never
 * while another flow runs). This is the self-healing answer to "sometimes
 * multiple armor pieces are unequipped": a wear-back that did not land is
 * no longer a piece stranded in the hotbar until the player notices.
 *
 * v4.4.5 FASTER ARMOR REPAIR: the waits v4.4.2 left behind are polls now,
 * not fixed naps. The swap confirms (unequip AND wear-back) are checked
 * EVERY tick from one step after the click - the flow moves on the moment
 * the synced view confirms, with the old total patience kept as the
 * give-up bound for server sync lag. The send gap is polled every tick
 * too: when the first send already repaired the piece, the wear-back
 * starts as soon as the damage drops instead of after the fixed gap
 * (send #2 still goes out exactly at gap end when nothing dropped - the
 * ghost-item race handling is untouched). And a CONFIRMED repaired
 * re-equip re-arms the repair key after the short repeat gap the bottle
 * drop has used since v4.4.3 instead of the full cooldown - the whole
 * set repairs in roughly half the dead time; every other ending (failure,
 * timeout, a restoration that did not land) keeps the full cooldown.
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
 * The staging slot is the configured repairSlot (default 3) while it is
 * EMPTY; when it holds an item, the LAST free pressable hotbar slot stages
 * instead and the occupant never moves (v4.4.2 - no relocation dance, no
 * displacement; a completely full hotbar refuses the request cleanly
 * before anything is clicked).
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

    public static final String VERSION = "4.5.0";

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
        /**
         * v4.5.0: true when the player's repair MACRO key sent the command
         * THIS tick (the host drains the keybind before building the
         * snapshot). The manual-mode watch uses it to timestamp the exact
         * "when did the player press the repair button" sample for the
         * {@link ManualProfile}.
         */
        public final boolean macroKeyPressed;

        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies) {
            this(playerActive, canClick, invScreenOpen, selectedHotbar, hotbar, main, armor,
                    replies, false, false, null, -1, -1, Integer.MAX_VALUE, false);
        }

        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies,
                        boolean screenClear, boolean nativeAvailable,
                        boolean[] hotbarKeyUsable, int healPotionSlot) {
            this(playerActive, canClick, invScreenOpen, selectedHotbar, hotbar, main, armor,
                    replies, screenClear, nativeAvailable, hotbarKeyUsable, healPotionSlot,
                    -1, Integer.MAX_VALUE, false);
        }

        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies,
                        boolean screenClear, boolean nativeAvailable,
                        boolean[] hotbarKeyUsable, int healPotionSlot,
                        int bottleSlot, int ticksSinceCombat) {
            this(playerActive, canClick, invScreenOpen, selectedHotbar, hotbar, main, armor,
                    replies, screenClear, nativeAvailable, hotbarKeyUsable, healPotionSlot,
                    bottleSlot, ticksSinceCombat, false);
        }

        /** v4.5.0: the full constructor (the macroKeyPressed telemetry). */
        public Snapshot(boolean playerActive, boolean canClick, boolean invScreenOpen,
                        int selectedHotbar,
                        ItemView[] hotbar, ItemView[] main, ItemView[] armor, String[] replies,
                        boolean screenClear, boolean nativeAvailable,
                        boolean[] hotbarKeyUsable, int healPotionSlot,
                        int bottleSlot, int ticksSinceCombat, boolean macroKeyPressed) {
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
            this.macroKeyPressed = macroKeyPressed;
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
         * v4.3.0: drop from the held stack - exactly the vanilla Q press
         * (EntityPlayerSP.dropOneItem: the C07 DROP_ITEM packet for one
         * item, or v4.4.3 whole-stack: the C07 DROP_ALL_ITEMS packet for the
         * entire held stack - the same code the real Ctrl+Q press runs).
         */
        void dropHeldItem(boolean dropAll);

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
         * the background executor. v4.4.2: the flow stages into a FREE slot
         * only - it never relocates an existing hotbar item (the brain
         * refuses the request instead when no hotbar slot is free).
         * Returns false when the helper could not be started (the brain
         * then falls back to the packet flow).
         */
        boolean startNativeFlow(int armorIndex, int hotbarE,
                                Snapshot snapshotAtStart);

        /**
         * v4.3.0: launch the external-exe BOTTLE DROP on the background
         * executor: select the bottle slot with a real key press, press the
         * drop key (one item per tap; v4.4.3 whole-stack: taps until the
         * slot is EMPTY), select the previous held slot again. The mod
         * verifies every step through the port - the exe only ever posts
         * keys. Returns false when the helper could not be started (the
         * brain falls back to the packet-mode drop).
         */
        boolean startNativeDrop(int bottleSlot, ItemView bottleView, int originalHeld,
                                boolean wholeStack, Snapshot snapshotAtStart);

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
         * v4.5.0: called at the end of EVERY flow terminal path. The host
         * closes the player's inventory screen when the FLOW was the one
         * that left it open (its own openInventory calls, or the helper
         * exe's E press) - the "inventory left open after the flow" report
         * can no longer happen through any ending. The reason names the
         * ending for the log.
         */
        void ensureInventoryClosed(String reason);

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
        /** v4.4.3: drop the WHOLE empty-bottle stack in one op (not one item). */
        public final boolean dropWholeStack;
        /**
         * v4.5.0: MANUAL-mode profiling. true = the flow replays the learned
         * repair press (the median delay, then the command through the exact
         * macro path) and keeps learning; false = it only keeps learning.
         * Samples are recorded even when off - see {@link ManualProfile}.
         */
        public final boolean manualProfile;

        /** Compatibility constructor: profiling off (the headless default). */
        public Settings(boolean enabled, String command, String successPattern,
                        String[] failurePatterns, int repairTimeoutTicks, int cooldownTicks,
                        int verifyDelayTicks, int stepDelayTicks, int settleTicks,
                        boolean humanize, boolean guiAssist, boolean exeMode,
                        boolean preferHealPotion, int repairSlotIndex, boolean autoWearBack,
                        int repairWaitTicks, boolean wearBackOnTimeout,
                        int autoRepairBelowPct, int autoRetryTicks, boolean dropEmptyBottles,
                        boolean dropWholeStack,
                        int mode, int macroKeyCode) {
            this(enabled, command, successPattern, failurePatterns,
                    repairTimeoutTicks, cooldownTicks, verifyDelayTicks,
                    stepDelayTicks, settleTicks, humanize, guiAssist, exeMode,
                    preferHealPotion, repairSlotIndex, autoWearBack,
                    repairWaitTicks, wearBackOnTimeout, autoRepairBelowPct,
                    autoRetryTicks, dropEmptyBottles, dropWholeStack,
                    mode, macroKeyCode, false);
        }

        public Settings(boolean enabled, String command, String successPattern,
                        String[] failurePatterns, int repairTimeoutTicks, int cooldownTicks,
                        int verifyDelayTicks, int stepDelayTicks, int settleTicks,
                        boolean humanize, boolean guiAssist, boolean exeMode,
                        boolean preferHealPotion, int repairSlotIndex, boolean autoWearBack,
                        int repairWaitTicks, boolean wearBackOnTimeout,
                        int autoRepairBelowPct, int autoRetryTicks, boolean dropEmptyBottles,
                        boolean dropWholeStack,
                        int mode, int macroKeyCode, boolean manualProfile) {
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
            this.dropWholeStack = dropWholeStack;
            this.mode = mode == MODE_SEMI || mode == MODE_FULL ? mode : MODE_MANUAL;
            this.autoSend = this.mode != MODE_MANUAL;
            this.macroKeyCode = macroKeyCode;
            this.manualProfile = manualProfile;
        }
    }

    // ------------------------------------------------------------------ state

    private static final int
            S_IDLE = 0, S_MOVE = 1, S_VERIFY_MOVE = 2, S_RESTORE = 3,
            S_PAUSED = 4,
            S_NATIVE = 5, // v3.0.0: the external exe runs the flow
            S_WATCH = 6,  // v4.3.0: piece held, watching for the repair
            S_BOTTLE = 8,   // v4.3.0: packet-mode bottle drop op
            S_DROP = 9,     // v4.3.0: exe-mode bottle drop op (waiting for the result)
            S_SEND = 10,    // v4.4.0: semi/full mode - the flow sends the repair
                            // command itself (twice, see stepSend)
            S_RECOVERY = 11; // v4.5.0: the recovery sweep re-equips a piece a
                             // finished flow left in its staging slot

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
    /**
     * v4.5.0: the manual-mode profile (null = profiling unavailable). The
     * SAME instance must be kept across /armorrepair reloads - the host
     * keeps it and passes it into every new brain, so the learned samples
     * survive a config reload (and, persisted, a restart).
     */
    private final ManualProfile profile;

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
    /**
     * v4.4.5: give-up bound of the early-confirm poll for the unequip swap.
     * The confirm is checked every tick; the bound keeps the old total
     * patience (step + 3x verify) before the swap is declared rejected.
     */
    private long verifyGiveUpAt;
    /** v4.4.5: the sync-lag debug line of the unequip poll logs once. */
    private boolean verifyLagLogged;
    /**
     * v4.4.5: tick of the last restore swap click. A re-click never lands
     * sooner than verifyDelayTicks after it - a second swap over a landed
     * but unsynced restore would toggle the piece back OFF the body.
     */
    private long lastSwapClickAt;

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

    // ---- v4.4.2 no-displacement rule ----------------------------------------
    // The v4.3.0 relocation machinery (displaced stack, fallback slot,
    // occupied-staging swap, where-did-it-land tracking) is GONE: the flow
    // stages into a FREE hotbar slot only and never moves an existing item.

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

    // ---- v4.5.0 the recovery sweep -----------------------------------------
    /**
     * One piece a finished flow left OUT of its armor slot (a wear-back the
     * server dropped mid-fight, a flow a death reset, ...). tickIdle runs
     * the S_RECOVERY sweep for it: the same verified number-key swap puts
     * it back on the body once the container is clickable again - bounded
     * re-clicks, one piece at a time, never while a real flow runs.
     */
    private static final class RecoveryRecord {
        final int armorSlot;      // container slot 5..8 the piece belongs to
        final int armorIndex;     // 0=helmet..3=boots
        final ItemView piece;     // the exact staged stack (id/count/damage)
        final int stagingSlot;    // hotbar index it sits in
        int clicksLeft = 3;       // total re-clicks across the sweep
        long giveUpAtTick;        // the sweep stops helping after this
        boolean announced;        // the one chat warning was shown

        RecoveryRecord(int armorSlot, int armorIndex, ItemView piece,
                       int stagingSlot, long nowTick) {
            this.armorSlot = armorSlot;
            this.armorIndex = armorIndex;
            this.piece = piece;
            this.stagingSlot = stagingSlot;
            this.giveUpAtTick = nowTick + 1200; // 60 s of sweep patience
        }
    }

    /** Pieces waiting for the recovery sweep (oldest first, capped at 4). */
    private final java.util.ArrayDeque<RecoveryRecord> recoveryQueue =
            new java.util.ArrayDeque<RecoveryRecord>();
    /** The record the S_RECOVERY sweep is currently working on. */
    private RecoveryRecord recovering;
    /** Poll bookkeeping for the recovery verify (mirrors S_RESTORE). */
    private long recoveryClickAt;
    private int recoveryWaitUntil;
    private boolean recoveryLagLogged;

    // ---- v4.3.0 wear-back watch ---------------------------------------------
    /** Damage of the held piece when the watch started. */
    private int watchStartDamage;
    /** flowTick at which the watch gives up. */
    private long watchDeadline;
    /** How the watch ended: "repaired", "timeout", "player", "gone" or null. */
    private String outcome;

    // ---- v4.5.0 manual-mode profiling (watch-phase bookkeeping) -------------
    /** flowTick the watch started (the delay samples measure from here). */
    private long watchStartFlowTick;
    /** true while a learned replay is scheduled / pending its second send. */
    private boolean replayArmed;
    /** flowTick at which the next replay send fires. */
    private long replayAtTick;
    /** Second (ghost-race) send budget for the current replay. */
    private int replaysLeft;
    /** Sends the replay made this watch (for the result bookkeeping). */
    private int replaysSentThisWatch;
    /** The player's macro-key sample was already recorded this watch. */
    private boolean macroSampleRecorded;

    // ---- v4.3.0 automatic trigger -------------------------------------------
    /** The running/last flow was started by the auto trigger. */
    private boolean autoRequested;
    /** Earliest tick for the next automatic flow (backoff after failures). */
    private long autoRetryUntil = 0;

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
        this(settings, null);
    }

    /** v4.5.0: with the manual-mode profile (may be null). */
    public RepairBrain(Settings settings, ManualProfile profile) {
        this.cfg = settings;
        this.profile = profile;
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

    /**
     * v4.4.6: true while a PACKET-mode flow is in a click phase (move,
     * verify, restore - the phases that send window clicks and keep the
     * inventory screen open; the send/watch states run with NO screen and
     * never lock). The host uses this to lock the player's keyboard/mouse
     * input for the duration ({@code lockInputDuringFlow}) - the stray
     * input that used to close the screen mid-swap, swap random slots or
     * corrupt the verifications cannot happen anymore.
     */
    public boolean isPacketClickPhase() {
        int st = state;
        return st == S_MOVE || st == S_VERIFY_MOVE || st == S_RESTORE
                || st == S_RECOVERY;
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
            case S_BOTTLE: return "BOTTLE(step " + step + ")";
            case S_DROP: return "DROP(exe bottle drop running)";
            case S_SEND: return "SEND(repair command)";
            case S_RECOVERY: return "RECOVERY(re-equipping a stranded piece)";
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
        // v4.5.0: WHY this piece - the full durability picture, always in the
        // debug log file (the "multiple armor pieces taken out and why"
        // tracking starts at the selection)
        StringBuilder sel = new StringBuilder("selection: ");
        for (int i = 0; i < 4; i++) {
            ItemView v = s.armor[3 - i];
            sel.append(PIECE_NAMES[i]).append("=");
            if (!v.isPresent() || v.maxDamage <= 0) {
                sel.append("none");
            } else {
                sel.append((v.maxDamage - v.damage) * 100 / v.maxDamage)
                        .append("% (").append(v.damage).append("/").append(v.maxDamage).append(")");
            }
            sel.append(i == 3 ? "" : " ");
        }
        out.log("debug", sel.toString() + " -> " + PIECE_NAMES[piece]
                + " (lowest remaining durability, " + bestPct + "% left)");
        // v4.4.2: the flow NEVER moves an existing hotbar item. The staging
        // slot is the CONFIGURED repairSlot while it is empty; when it holds
        // an item, the LAST free pressable hotbar slot stages instead - the
        // occupant never moves, before or after the flow. With no free
        // hotbar slot anywhere the request is refused BEFORE anything is
        // clicked (the v4.3.1 occupied-swap displacement is gone: vanilla's
        // getFirstEmptyStack jump was exactly the "my sword moved" bug this
        // rule exists to prevent).
        int staging = cfg.repairSlotIndex;
        if (s.hotbar[staging].isPresent()) {
            int free = -1;
            for (int i = 8; i >= 0; i--) {
                if (i == staging) continue;
                if (!s.hotbar[i].isPresent()) {
                    if (cfg.exeMode && s.nativeAvailable && !hotbarKeyUsable(s, i)) {
                        continue; // empty, but the helper cannot press it
                    }
                    free = i;
                    break;
                }
            }
            if (free < 0) {
                return "full hotbar";
            }
            staging = free;
        } else if (cfg.exeMode && s.nativeAvailable && !hotbarKeyUsable(s, staging)) {
            // empty, but the helper cannot press its digit (mouse-bound) -
            // refuse here instead of aborting inside the started exe flow
            return "mouse bound slot";
        }
        if (test) {
            testActive = true;
            out.testLine("info", "TEST: holding the " + PIECE_NAMES[piece] + " ("
                    + s.armor[3 - piece].damage + "/" + s.armor[3 - piece].maxDamage
                    + " durability used, " + bestPct + "% left) - the [AR-TEST] verdict "
                    + "follows in a few seconds.");
        }
        startFlow(piece, staging, s, out);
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
        if ("full hotbar".equals(reason))
            return "all your hotbar slots are occupied - free one slot "
                    + "(or pick another repair slot with /armorrepair slot N)";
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
            case S_MOVE: stepMove(s, out); break;
            case S_VERIFY_MOVE: stepVerifyMove(s, out); break;
            case S_RESTORE: stepRestore(s, out); break;
            case S_RECOVERY: stepRecovery(s, out); break;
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
        // v4.5.0: the recovery sweep has TOP priority - a stranded piece is
        // re-equipped before anything else (before a queued manual request,
        // before the auto trigger, before the bottle drop), so a flow never
        // pulls a second piece off the body while one is still out.
        if (pendingRecovery(s, out)) {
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

    /**
     * v4.5.0: start the recovery sweep for the oldest stranded piece when
     * the world allows it (idle brain, clickable container, the piece still
     * verifiably in its staging slot and its armor slot still free). The
     * sweep also clears itself silently when the PLAYER re-equipped the
     * piece, and gives up when the record expired.
     *
     * @return true when this tick was spent on recovery (or the queue head
     *         was cleared silently) - the caller does nothing else
     */
    private boolean pendingRecovery(Snapshot s, Output out) {
        if (isBusy() || recoveryQueue.isEmpty() || recovering != null) {
            return false;
        }
        RecoveryRecord r = recoveryQueue.peek();
        // silent self-clears first: the player fixed it, or the piece is gone
        boolean onBody = s.slotView(r.armorSlot).isPresent()
                && s.slotView(r.armorSlot).sameType(r.piece);
        boolean inStage = s.hotbar[r.stagingSlot] != null
                && s.hotbar[r.stagingSlot].isPresent()
                && s.hotbar[r.stagingSlot].sameType(r.piece);
        if (onBody) {
            recoveryQueue.poll(); // the player re-equipped it - nothing to do
            out.log("info", "recovery: the " + PIECE_NAMES[r.armorIndex]
                    + " is already back on the body - record cleared");
            return recoveryQueue.isEmpty(); // spend this tick only when more work remains
        }
        if (!inStage) {
            recoveryQueue.poll(); // the piece left the staging slot on its own
            int found = locateStack(s, r.piece);
            out.log("warn", "recovery: the " + PIECE_NAMES[r.armorIndex]
                    + " left its staging slot before the sweep ran"
                    + (found >= 0 ? " (it is now in " + slotName(found) + ")"
                        : " - check your inventory"));
            return recoveryQueue.isEmpty();
        }
        if (ticks > r.giveUpAtTick) {
            recoveryQueue.poll();
            out.log("error", "recovery: gave up on the " + PIECE_NAMES[r.armorIndex]
                    + " (still in hotbar slot " + (r.stagingSlot + 1)
                    + " after 60s) - move it back by hand");
            return recoveryQueue.isEmpty();
        }
        // the real sweep: the armor slot must be EMPTY (a foreign stack there
        // would be displaced by the click - the inviolable rule)
        if (!s.canClick || s.slotView(r.armorSlot).isPresent()) {
            return false; // wait (no state change - checked again next idle tick)
        }
        recovering = recoveryQueue.poll();
        recoveryWaitUntil = 0;
        recoveryLagLogged = false;
        waitUntil = flowTicks; // neutralize any stale step gate from the last flow
        state = S_RECOVERY;
        step = 0;
        if (!recovering.announced) {
            recovering.announced = true;
            out.chatLine("warn", "recovering: putting the " + PIECE_NAMES[r.armorIndex]
                    + " from hotbar slot " + (r.stagingSlot + 1) + " back on your body");
        }
        out.log("warn", "=== RECOVERY: re-equipping the " + PIECE_NAMES[r.armorIndex]
                + " from hotbar slot " + (r.stagingSlot + 1) + " into armor slot "
                + r.armorSlot + " (" + recovering.clicksLeft + " clicks left, "
                + r.piece + ") ===");
        return true;
    }

    /**
     * v4.5.0: the recovery sweep - ONE verified number-key swap (the exact
     * S_RESTORE machinery, tightened): the staged piece goes back into its
     * armor slot, the confirm is polled, bounded re-clicks recover a dropped
     * click. Success clears the record (and the sweep continues with the
     * next stranded piece on a later idle tick); final failure gives up for
     * THIS record (the player is told where the piece sits).
     */
    private void stepRecovery(Snapshot s, Output out) {
        RecoveryRecord r = recovering;
        if (r == null) {
            reset("recovery record lost", out);
            return;
        }
        switch (step) {
            case 0: // verify preconditions one more time, then the swap click
                if (flowTicks < waitUntil || flowTicks < recoveryWaitUntil) return;
                boolean onBodyNow = s.slotView(r.armorSlot).isPresent()
                        && s.slotView(r.armorSlot).sameType(r.piece);
                boolean inStageNow = s.hotbar[r.stagingSlot] != null
                        && s.hotbar[r.stagingSlot].isPresent()
                        && s.hotbar[r.stagingSlot].sameType(r.piece);
                if (onBodyNow) {
                    finishRecovery(r, out, "the piece is already back on the body");
                    return;
                }
                if (!inStageNow) {
                    int found = locateStack(s, r.piece);
                    out.log("error", "recovery: the " + PIECE_NAMES[r.armorIndex]
                            + " left its staging slot mid-sweep"
                            + (found >= 0 ? " (it is now in " + slotName(found) + ")"
                                : " - check your inventory"));
                    giveUpRecovery(r, out);
                    return;
                }
                if (s.slotView(r.armorSlot).isPresent()) {
                    giveUpRecovery(r, out); // the armor slot filled mid-sweep
                    return;
                }
                if (!ensureScreen(s, out)) return;
                out.log("info", "recovery click: swap hotbar " + r.stagingSlot
                        + " back into armor slot " + r.armorSlot
                        + " [player-style number-key swap]");
                out.clickSwap(r.armorSlot, r.stagingSlot);
                recoveryClickAt = flowTicks;
                step = 1;
                recoveryWaitUntil = 0; // polled every tick from now
                return;
            case 1: {
                // the same both-sides verification as S_RESTORE step 1, but
                // TYPE-based: the sweep runs late and the piece's damage may
                // have drifted (the player repaired it in the hotbar) - the
                // id is what the swap moves
                ItemView inArmor = s.slotView(r.armorSlot);
                ItemView inStage = s.hotbar[r.stagingSlot];
                boolean bodyHasPiece = inArmor.isPresent()
                        && inArmor.sameType(r.piece);
                boolean stageStillHolds = inStage != null && inStage.isPresent()
                        && inStage.sameType(r.piece);
                if (bodyHasPiece && !stageStillHolds) {
                    out.log("info", "recovery VERIFIED: the " + PIECE_NAMES[r.armorIndex]
                            + " is back in armor slot " + r.armorSlot + ", damage "
                            + inArmor.damage + "/" + inArmor.maxDamage);
                    closeOurScreen(s, out);
                    finishRecovery(r, out, "re-equipped (verified)");
                    return;
                }
                if (bodyHasPiece && stageStillHolds) {
                    // the exchange happened between two same-type stacks -
                    // the piece counts as on the body
                    out.log("info", "recovery: same-type stacks on both sides - the "
                            + PIECE_NAMES[r.armorIndex] + " counts as restored");
                    closeOurScreen(s, out);
                    finishRecovery(r, out, "restored (same-type exchange)");
                    return;
                }
                if (!bodyHasPiece && stageStillHolds) {
                    // the click did not land (yet) - poll, then bounded re-clicks
                    if (flowTicks - recoveryClickAt < cfg.verifyDelayTicks) {
                        return;
                    }
                    if (recovering.clicksLeft > 0) {
                        recovering.clicksLeft--;
                        if (!recoveryLagLogged) {
                            recoveryLagLogged = true;
                            out.log("warn", "recovery: the swap did not land (server "
                                    + "dropped/undone it?) - re-clicking");
                        }
                        if (!ensureScreen(s, out)) return;
                        out.clickSwap(r.armorSlot, r.stagingSlot);
                        recoveryClickAt = flowTicks;
                        return;
                    }
                    giveUpRecovery(r, out);
                    return;
                }
                // the piece is neither on the body nor in the staging slot
                int found = locateStack(s, r.piece);
                out.log("error", "recovery: the " + PIECE_NAMES[r.armorIndex]
                        + " is no longer in hotbar slot " + (r.stagingSlot + 1)
                        + " and did not land in armor slot " + r.armorSlot
                        + (found >= 0 ? " - it is now in " + slotName(found)
                            : " - check your inventory"));
                giveUpRecovery(r, out);
                return;
            }
            default:
                giveUpRecovery(r, out);
        }
    }

    /** Recovery succeeded (or became unnecessary): clear and go idle. */
    private void finishRecovery(RecoveryRecord r, Output out, String how) {
        out.log("info", "=== RECOVERY DONE for the " + PIECE_NAMES[r.armorIndex]
                + ": " + how + " ===");
        recovering = null;
        cooldownUntil = ticks + REPAIR_REPEAT_GAP_TICKS;
        state = S_IDLE;
    }

    /** Recovery failed for good: report, drop the record, go idle. */
    private void giveUpRecovery(RecoveryRecord r, Output out) {
        out.log("error", "=== RECOVERY FAILED for the " + PIECE_NAMES[r.armorIndex]
                + " - it is still in hotbar slot " + (r.stagingSlot + 1)
                + ": put it back by hand ===");
        out.chatLine("fail", "could not re-equip the " + PIECE_NAMES[r.armorIndex]
                + " automatically - it is still in hotbar slot " + (r.stagingSlot + 1)
                + ", put it back by hand");
        recovering = null;
        cooldownUntil = ticks + cfg.cooldownTicks;
        state = S_IDLE;
    }

    /**
     * v4.5.0: enqueue a stranded piece for the recovery sweep. Called from
     * the flow terminal paths when the piece ended the flow OUT of its
     * armor slot but still verifiably in its staging slot.
     */
    private void enqueueRecovery(int armorIndex, int stagingSlot, ItemView piece) {
        if (piece == null || !piece.isPresent()) return;
        if (recoveryQueue.size() >= 4) {
            recoveryQueue.poll(); // drop the oldest - four stranded pieces
                                  // means the player must look anyway
        }
        recoveryQueue.add(new RecoveryRecord(ARMOR_SLOTS[armorIndex], armorIndex,
                piece, stagingSlot, ticks));
        out2log("recovery queued: the " + PIECE_NAMES[armorIndex]
                + " will be re-equipped from hotbar slot " + (stagingSlot + 1)
                + " as soon as the game is clickable again");
    }

    /**
     * v4.5.0: the host-installed sink for out-of-flow brain messages (the
     * recovery-queue bookkeeping). The headless JVM has no Minecraft classes
     * and runs WITHOUT a sink - the messages are simply dropped there. The
     * real host (ArmorRepairHandler) installs one at construction.
     */
    public interface LogSink {
        void note(String message);
    }

    private static volatile LogSink logSink;

    /** The host installs its logging bridge once at startup. */
    public static void setLogSink(LogSink sink) {
        logSink = sink;
    }

    /** The brain has no logger outside a flow - goes to the installed sink. */
    private static void out2log(String message) {
        LogSink s = logSink;
        if (s != null) {
            s.note(message);
        }
    }

    private static String pct(ItemView v) {
        return String.valueOf(Math.max(0, (v.maxDamage - v.damage) * 100 / Math.max(1, v.maxDamage)));
    }

    // ---------------------------------------------------------- bottle drop

    /** The player must be this calm (ticks without attack/use/damage) before
     *  the bottle drop may touch the held slot. */
    public static final int COMBAT_CALM_TICKS = 40; // 2 s

    /** v4.4.3: after a SUCCESSFUL bottle drop the next one may start after
     *  this gap (another empty bottle in the hotbar + the player still calm)
     *  instead of the full cooldown - a calm player clears every bottle slot
     *  within seconds instead of one per cooldown window. A FAILED drop
     *  keeps the full cooldown (the 5 s quiet-down for aborts stays). */
    public static final int BOTTLE_REPEAT_GAP_TICKS = 10; // 0.5 s

    /**
     * v4.3.0: hold-and-drop the empty glass bottles from the hotbar - the
     * leftovers of drunk potions. ONE SLOT per op (v4.4.3: its WHOLE stack
     * with dropWholeStack); a success re-arms after
     * {@link #BOTTLE_REPEAT_GAP_TICKS}, so every bottle slot clears within
     * the same calm window. Gated hard: idle brain, cooldown passed,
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
            if (out.startNativeDrop(bottleSlot, bottleView, bottleHeldRestore,
                    cfg.dropWholeStack, s)) {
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
                out.log("info", "drop: pressing the drop key over the empty bottle in "
                        + "slot " + (bottleSlot + 1)
                        + (cfg.dropWholeStack
                            ? " [vanilla Ctrl+Q: C07 DROP_ALL_ITEMS - the whole stack]"
                            : " [vanilla Q: C07 DROP_ITEM - one item]"));
                out.dropHeldItem(cfg.dropWholeStack);
                step = 2;
                waitUntil = flowTicks + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                return;
            case 2: { // verify the count dropped, then the next slot or restore
                ItemView now = s.hotbar[bottleSlot];
                int nowCount = now != null && now.isPresent() ? now.count : 0;
                if (nowCount >= bottleView.count) {
                    abortBottle(out, "the bottle count did not drop - nothing was lost");
                    return;
                }
                out.log("info", "drop confirmed: the bottle is gone from slot "
                        + (bottleSlot + 1));
                // v4.4.4: chain to the NEXT hotbar slot that still holds the
                // bottle - one op clears the whole hotbar, the held item is
                // restored once at the very end (the scan uses the LIVE
                // snapshot, so it only ever touches verified bottle slots)
                for (int i = 0; i < 9; i++) {
                    ItemView v = s.hotbar[i];
                    if (i != bottleSlot && v != null && v.isPresent()
                            && v.id == bottleView.id) {
                        bottleSlot = i;
                        bottleView = v;
                        step = 0; // select + re-verify the next slot
                        waitUntil = flowTicks
                                + delay(cfg.stepDelayTicks + cfg.verifyDelayTicks);
                        return;
                    }
                }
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
        // v4.4.3: a SUCCESSFUL drop re-arms after a short gap - the next
        // empty-bottle slot drops within the same calm window instead of
        // waiting the full cooldown (failure keeps the long quiet-down)
        cooldownUntil = ticks + BOTTLE_REPEAT_GAP_TICKS;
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

    private void startFlow(int armorIndex, int stagingSlot, Snapshot s, Output out) {
        this.armorIndex = armorIndex;
        this.armorSlot = ARMOR_SLOTS[armorIndex];
        this.armorSnapshot = s.armor[3 - armorIndex];
        this.originalHeld = s.selectedHotbar;
        this.hotbarE = stagingSlot;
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
        this.verifyGiveUpAt = 0;
        this.verifyLagLogged = false;
        this.lastSwapClickAt = 0;
        this.screenOpenByUs = false;
        this.screenOpenTries = 0;
        this.flowStartedAt = ticks;

        if (testActive) {
            out.log("info", "=== TEST MODE: exactly one piece, cooldown untouched ===");
        } else {
            // THE ONE pre-swap chat line (v4.3.1: the watch prompt is merged
            // into it - a full cycle now costs exactly two chat lines, the
            // hint and the outcome). WHAT will move WHERE, before anything
            // is clicked; "auto:" when the flow triggered itself. v4.4.2:
            // the staging slot is always a FREE slot - when the configured
            // repair slot is occupied, the hint says so and promises the
            // occupant stays exactly where it is.
            String moves;
            if (stagingSlot != cfg.repairSlotIndex) {
                moves = "your stack in slot " + (cfg.repairSlotIndex + 1)
                        + " stays where it is - nothing of yours is moved";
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
            if (out.startNativeFlow(armorIndex, hotbarE, s)) {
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

        out.log("info", "plan: swap " + PIECE_NAMES[armorIndex] + " (container slot "
                + armorSlot + ") with hotbar slot " + stagingSlot + "; held slot "
                + originalHeld + " is restored at the end"
                + (stagingSlot != cfg.repairSlotIndex
                    ? " (the configured slot " + (cfg.repairSlotIndex + 1)
                        + " is occupied and stays untouched)"
                    : ""));
        state = S_MOVE;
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
     * v4.3.1: where is the repaired piece now? Scans the hotbar first, then
     * the main inventory, then the armor slots, and returns the first
     * container slot holding the item id. Best effort, for the
     * failed-restoration tracking lines only.
     */
    private int locateStack(Snapshot s, ItemView target) {
        if (target == null || !target.isPresent()) return -1;
        for (int i = 0; i < 9; i++) {
            ItemView v = s.hotbar[i];
            if (v != null && v.isPresent() && v.id == target.id) return 36 + i;
        }
        for (int m = 0; m < 27; m++) {
            ItemView v = s.main[m];
            if (v != null && v.isPresent() && v.id == target.id) return 9 + m;
        }
        for (int a = 0; a < 4; a++) {
            int slot = 5 + a;
            ItemView v = s.armor[3 - a];
            if (v != null && v.isPresent() && v.id == target.id) return slot;
        }
        return -1;
    }

    /** Where the repaired piece itself is now (failed-restoration tracking). */
    private int locatePiece(Snapshot s) {
        return locateStack(s, armorSnapshot);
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

    // -------------------------------------------------------------- watch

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
            disarmReplay();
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
        // v4.5.0 PROFILING - the player's own repair key press: one exact
        // "hold -> press" sample per watch, MANUAL mode only (in semi/full
        // the exe taps the real macro key itself - that press is the FLOW's,
        // never a player sample).
        if (s.macroKeyPressed && cfg.mode == MODE_MANUAL && profile != null
                && !macroSampleRecorded) {
            macroSampleRecorded = true;
            profile.recordSample((int) Math.max(1, flowTicks - watchStartFlowTick),
                    "macro");
            out.log("info", "profile: learned your press - the repair key landed "
                    + String.format("%.1f", (flowTicks - watchStartFlowTick) / 20.0)
                    + "s after the hold (" + profile.summary() + ")");
        }
        // v4.5.0 PROFILING - the learned replay: the flow sends the command
        // after the learned delay, exactly like the player's own macro press
        // (the same chat-Enter mirror; the second send after the gap catches
        // the ghost-item race). Skipped the moment the repair already landed.
        if (replayArmed && flowTicks >= replayAtTick
                && stage.damage >= watchStartDamage) {
            out.log("info", "profile: replaying your repair press ("
                    + cfg.command + ") - " + (replaysSentThisWatch == 0
                        ? "first send" : "ghost-race second send"));
            out.sendChat(cfg.command);
            replaysSentThisWatch++;
            if (profile != null) profile.noteReplaySent();
            if (replaysLeft > 0) {
                replaysLeft--;
                replayAtTick = flowTicks + SEND_GAP_TICKS;
            } else {
                disarmReplay();
            }
        }
        if (stage.maxDamage > 0 && stage.damage < watchStartDamage) {
            outcome = "repaired";
            noteWatchRepairLanded(out);
            out.log("info", "repair detected: damage " + watchStartDamage + " -> "
                    + stage.damage + "/" + stage.maxDamage + " - re-equipping the "
                    + PIECE_NAMES[armorIndex]);
            state = S_RESTORE;
            step = 0;
            waitUntil = flowTicks + delay(cfg.settleTicks);
            return;
        }
        if (flowTicks >= watchDeadline) {
            disarmReplay();
            if (replaysSentThisWatch > 0 && profile != null) {
                profile.noteReplayResult(false); // the mimicry did not repair
                out.log("warn", "profile: the replayed press did NOT repair the "
                        + PIECE_NAMES[armorIndex] + " within the watch - result counted");
            }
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

    /** The watch observed the repair landing: profiling bookkeeping. */
    private void noteWatchRepairLanded(Output out) {
        if (profile == null) return;
        if (replaysSentThisWatch > 0) {
            profile.noteReplayResult(true); // the mimicry repaired the piece
        } else if (!macroSampleRecorded && cfg.mode == MODE_MANUAL) {
            // no replay, no macro press - the player typed the command:
            // still a valid "hold -> repaired" sample, source chat
            profile.recordSample((int) Math.max(1, flowTicks - watchStartFlowTick),
                    "chat");
            out.log("info", "profile: learned your typed repair - the damage dropped "
                    + String.format("%.1f", (flowTicks - watchStartFlowTick) / 20.0)
                    + "s after the hold (" + profile.summary() + ")");
        }
    }

    /** v4.5.0: stop the scheduled replay (watch over or repair landed). */
    private void disarmReplay() {
        replayArmed = false;
        replaysLeft = 0;
    }

    private void stepMove(Snapshot s, Output out) {
        if (flowTicks < waitUntil) return;
        // the one inviolable rule, re-checked at click time: a pickup can
        // fill the staging slot between selection and this click, and a
        // mode-2 swap with a non-empty slot relocates the displaced item
        // (the v1.x sword jump). The staging slot was chosen EMPTY and any
        // stack there aborts - nothing is ever displaced.
        if (s.hotbar[hotbarE].isPresent()) {
            fail(out, "hotbar slot " + (hotbarE + 1) + " holds an unexpected stack "
                    + "(picked something up?) - nothing was clicked, nothing was moved");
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
        // v4.4.5: the confirm is POLLED, not waited out - first check one
        // step after the click, then every tick, so the flow moves on the
        // moment the synced view confirms the swap. The give-up bound keeps
        // the old total patience (step + 3x verify) for server sync lag.
        waitUntil = flowTicks + delay(cfg.stepDelayTicks);
        verifyGiveUpAt = flowTicks + delay(cfg.stepDelayTicks
                + 3 * cfg.verifyDelayTicks);
        verifyLagLogged = false;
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
                    // v4.5.0: profiling bookkeeping for this watch
                    watchStartFlowTick = flowTicks;
                    macroSampleRecorded = false;
                    replaysSentThisWatch = 0;
                    replayArmed = false;
                    if (cfg.mode == MODE_MANUAL && cfg.manualProfile
                            && profile != null && profile.hasData()) {
                        int learned = profile.learnedDelayTicks();
                        long deadlineSlack = (watchDeadline - flowTicks) - SEND_GAP_TICKS;
                        if (learned > 0 && deadlineSlack > 0) {
                            replayArmed = true;
                            replaysLeft = 1; // the ghost-race second send
                            replayAtTick = flowTicks + Math.min(learned,
                                    (int) deadlineSlack);
                            out.log("info", "profile: mimicking your repair press in "
                                    + String.format("%.1f", (replayAtTick - flowTicks) / 20.0)
                                    + "s (learned from " + profile.sampleCount()
                                    + " samples) - the flow sends \"" + cfg.command
                                    + "\" like your macro key would");
                        }
                    }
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
                // v4.4.5: view still shows the original state - the swap was
                // rejected/undone, or the sync is still in flight. Poll every
                // tick until the give-up bound before declaring it rejected.
                // (Unlike the old retry loop this poll no longer eats the
                // restore re-click budget - the wear-back keeps both.)
                if (flowTicks < verifyGiveUpAt) {
                    if (!verifyLagLogged) {
                        verifyLagLogged = true;
                        out.log("debug", "armor swap not visible yet (sync lag?), polling");
                    }
                    waitUntil = flowTicks + 1;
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
     * repairs. v4.4.5: the gap is POLLED every tick - when the first send
     * DID repair the piece (the damage drops mid-gap) the flow skips the
     * second send and starts the wear-back immediately instead of waiting
     * the gap out.
     */
    public static final int SEND_GAP_TICKS = 15;

    /**
     * v4.4.5: a CONFIRMED repaired re-equip (the piece verified back on the
     * body) re-arms the repair key after this gap instead of the full
     * cooldown - the same rule the bottle drop has used since v4.4.3. The
     * whole set repairs in roughly half the dead time: piece done, press
     * the key again, the next piece goes. Every other ending - failure,
     * timeout, a restoration that did not land - keeps the full
     * cooldownTicks quiet-down.
     */
    public static final int REPAIR_REPEAT_GAP_TICKS = 10; // 0.5 s

    /**
     * v4.4.0 SEMI/FULL modes, packet path: the flow sends the configured
     * repair command TWICE through the exact chat-Enter mirror
     * ({@code Output.sendChat} - the same packet a typed line or a macro
     * key press produces), then hands over to the wear-back watch. The
     * piece must still be held in the staging slot at every send.
     */
    private void stepSend(Snapshot s, Output out) {
        switch (step) {
            case 0: // the piece must still be staged, then send #1
                if (flowTicks < waitUntil) return;
                if (!stagedPieceIntact(s)) {
                    pieceLeftDuringSend(s, out);
                    return;
                }
                out.log("info", "sending the repair command (1/2): " + cfg.command);
                out.sendChat(cfg.command);
                step = 1;
                waitUntil = flowTicks + delay(SEND_GAP_TICKS);
                return;
            case 1: // the gap, POLLED every tick (v4.4.5): when send #1
                    // already repaired the piece the flow skips send #2 the
                    // moment the damage drops; send #2 still goes out exactly
                    // at gap end when nothing dropped
                if (!stagedPieceIntact(s)) {
                    pieceLeftDuringSend(s, out);
                    return;
                }
                ItemView stage = s.hotbar[hotbarE];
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
                if (flowTicks >= waitUntil) {
                    out.log("info", "sending the repair command (2/2): " + cfg.command);
                    out.sendChat(cfg.command);
                    watchDeadline = flowTicks + cfg.repairWaitTicks;
                    state = S_WATCH;
                    step = 0;
                    waitUntil = flowTicks;
                }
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
                if (!armorMoved) { step = 4; return; }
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
                    step = 4;
                    waitUntil = flowTicks;
                    return;
                }
                if (!ensureScreen(s, out)) return;
                out.log("info", "click: swap " + (rollback ? "(rollback) " : "") + "hotbar "
                        + hotbarE + " back into armor slot " + armorSlot
                        + " [player-style number-key swap]");
                out.clickSwap(armorSlot, hotbarE);
                step = 1;
                // v4.4.5: the same early-confirm poll as the unequip swap -
                // confirmed the moment the synced view shows the piece back
                // on the body. A RE-CLICK never lands sooner than
                // verifyDelayTicks after the last click: a second swap over
                // a landed-but-unsynced restore would toggle the piece back
                // OFF the body.
                waitUntil = flowTicks + delay(cfg.stepDelayTicks);
                lastSwapClickAt = flowTicks;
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
                    step = 4;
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
                    step = 4;
                    waitUntil = flowTicks;
                    return;
                }
                if (!bodyHasPiece && stageStillHoldsPiece) {
                    // the view still shows the original state - the swap was
                    // rejected/undone by the server. v4.4.5: the confirm is
                    // polled every tick, but a re-click waits out the settle
                    // window since the last click first.
                    if (flowTicks - lastSwapClickAt < cfg.verifyDelayTicks) {
                        waitUntil = flowTicks + 1;
                        return;
                    }
                    if (retriesLeft-- > 0) {
                        out.log("warn", "the " + PIECE_NAMES[armorIndex] + " is still in "
                                + "hotbar slot " + (hotbarE + 1) + " - the restore swap did "
                                + "not land, re-sending it once");
                        out.clickSwap(armorSlot, hotbarE);
                        lastSwapClickAt = flowTicks;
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
                    step = 4;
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
                step = 4;
                return;
            }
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
        if (rollback) {
            // v4.5.0: the ROLLBACK itself cannot proceed (this fail() fired
            // while a rollback was already running - e.g. the armor slot
            // filled with a foreign stack mid-rollback). The old code
            // re-entered the rollback forever; now the loop ends here and
            // the staged piece is handed to the recovery sweep, which
            // re-verifies everything against the live inventory before it
            // clicks anything.
            out.log("error", "the rollback itself cannot proceed - the staged piece "
                    + "goes to the recovery sweep");
            closeOurScreen(null, out);
            out.ensureInventoryClosed("rollback failure: " + reason);
            if (armorMoved && armorIndex >= 0 && armorIndex <= 3) {
                enqueueRecovery(armorIndex, hotbarE, armorSnapshot);
            }
            cooldownUntil = ticks + cfg.cooldownTicks;
            state = S_IDLE;
            return;
        }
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
        // v4.5.0: belt-and-braces - the host closes a flow-left inventory
        // screen at EVERY terminal path (the "inventory left open" report)
        out.ensureInventoryClosed("flow end (outcome=" + outcome + ")");
        long dur = ticks - flowStartedAt;
        // v4.3.1: THE TRUTH CHECK - the outcome wording is derived from the
        // synced inventory state, never from what the flow attempted. The
        // mod must never claim "back on your body" while the piece is still
        // sitting in the repair slot.
        boolean onBody = s.slotView(armorSlot).isPresent()
                && s.slotView(armorSlot).sameType(armorSnapshot);
        // v4.4.5: a CONFIRMED repaired re-equip re-arms after the short
        // repeat gap (the bottle drop's rule); everything else - failures,
        // timeouts, restorations that did not land - keeps the full cooldown
        cooldownUntil = ticks + (!rollback && "repaired".equals(outcome) && onBody
                ? REPAIR_REPEAT_GAP_TICKS : cfg.cooldownTicks);
        boolean wasAuto = autoRequested;
        if (autoRequested && (!"repaired".equals(outcome) || !onBody)) {
            // an automatic flow that did not CONFIRM a repaired re-equip
            // backs off - the player must not get a swap/hold/timeout loop
            // mid-fight (a failed restoration counts as unconfirmed)
            autoRetryUntil = ticks + cfg.autoRetryTicks;
        }
        autoRequested = false;
        // v4.5.0: a flow that ended with the piece OFF the body but still
        // verifiably in its staging slot enqueues the recovery sweep - the
        // intense-PvP "multiple armor pieces are unequipped" report ends
        // here. ONLY the endings that WERE SUPPOSED to re-equip (a repaired
        // or timed-out wear-back, a rollback) enqueue; the hold-only endings
        // (outcome null: wearBackOnTimeout=false, the v4.2.2 contract, and
        // the test hold) leave the piece in the player's hand BY DESIGN and
        // must never be "recovered" unrepaired.
        if (!onBody && armorMoved
                && (restoreFailed || "repaired".equals(outcome)
                    || "timeout".equals(outcome))) {
            ItemView stagedNow = s.hotbar[hotbarE];
            if (stagedNow != null && stagedNow.isPresent()
                    && stagedNow.sameType(armorSnapshot)) {
                enqueueRecovery(armorIndex, hotbarE, stagedNow);
            }
        }
        if (testActive) {
            finishTest(out, dur);
            return;
        }
        ItemView pieceNow = s.slotView(armorSlot).sameType(armorSnapshot)
                ? s.slotView(armorSlot)
                : (s.hotbar[hotbarE] != null && s.hotbar[hotbarE].isPresent()
                    ? s.hotbar[hotbarE] : armorSnapshot);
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
                    + pct(pieceNow) + "% left) - back on your body");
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
                    + "repair key to try again");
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
                    + " when you are done");
            out.log("info", "=== hold DONE: " + PIECE_NAMES[armorIndex] + " is held in hotbar slot "
                    + (hotbarE + 1) + " after " + dur + " ticks ("
                    + String.format("%.1f", dur / 20.0)
                    + "s); no command was sent - the player repairs and re-equips ===");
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
            ItemView stagedView = null;
            if (wornClaim) {
                ItemView wornNow = s != null ? s.slotView(ARMOR_SLOTS[armorIndex]) : null;
                onBody = wornNow != null && wornNow.isPresent()
                        && wornNow.sameType(armorSnapshot);
                ItemView stageNow = s != null && hotbarE >= 0 && hotbarE <= 8
                        ? s.hotbar[hotbarE] : null;
                stillInStage = stageNow != null && stageNow.isPresent()
                        && stageNow.sameType(armorSnapshot);
                stagedView = stillInStage ? stageNow : null;
            }
            if (wornClaim && !onBody && stillInStage) {
                out.chatLine("fail", "restoration FAILED - the " + PIECE_NAMES[armorIndex]
                        + " is NOT back on your body (it is still in hotbar slot "
                        + (hotbarE + 1) + ") - put it back by hand");
                out.log("warn", "=== exe flow claimed a re-equip but the " + PIECE_NAMES[armorIndex]
                        + " is still in hotbar slot " + (hotbarE + 1)
                        + " after " + dur + " ticks - reported as a failed restoration ===");
                // v4.5.0: the recovery sweep takes it from here
                enqueueRecovery(armorIndex, hotbarE, stagedView);
                state = S_IDLE;
                return;
            }
            // v4.3.0: the note IS the outcome line (hold-only, repaired and
            // re-equipped, or re-equipped unrepaired) - the flow words it,
            // the brain picks the color
            String note = r.note != null ? r.note : PIECE_NAMES[armorIndex]
                    + " is HELD in your hand (hotbar slot " + (hotbarE + 1) + ")";
            if (wornClaim && !onBody && !stillInStage) {
                // the flow says worn but the piece is neither on the body nor
                // in the staging slot - the honest line is a warning
                out.chatLine("warn", note + " - but the " + PIECE_NAMES[armorIndex]
                        + " is not where it should be; check your inventory");
                out.log("warn", "=== exe flow claimed a re-equip but the " + PIECE_NAMES[armorIndex]
                        + " is neither equipped nor in hotbar slot " + (hotbarE + 1)
                        + " after " + dur + " ticks ===");
            } else if (r.note != null && r.note.startsWith("WARN:")) {
                out.chatLine("warn", r.note.substring(5).trim());
            } else {
                if (wornClaim && onBody && !stillInStage) {
                    // v4.4.5: a CONFIRMED repaired re-equip re-arms after the
                    // short repeat gap - the next piece goes right away
                    cooldownUntil = ticks + REPAIR_REPEAT_GAP_TICKS;
                }
                out.chatLine("success", note);
            }
            out.log("info", "=== exe flow DONE: " + r.note + " (flow " + dur + " ticks) ===");
        }

        state = S_IDLE;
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
            // v4.4.3: success re-arms after the short repeat gap (the next
            // bottle slot drops within the same calm window)
            cooldownUntil = ticks + BOTTLE_REPEAT_GAP_TICKS;
        } else {
            out.log("warn", "=== exe bottle drop FAILED: " + r.failReason + " ===");
            if (r.note != null && r.note.startsWith("MANUAL")) {
                out.chatLine("warn", r.note);
            } else {
                // v4.3.1: console only - a bottle that stayed is harmless
                out.log("warn", "exe bottle drop failed - the empty bottle stays in slot "
                        + (bottleSlot + 1));
            }
            cooldownUntil = ticks + cfg.cooldownTicks;
        }
        bottleSlot = -1;
        bottleView = null;
        state = S_IDLE;
    }

    private void emergencyAbort(Output out, Snapshot s) {
        closeOurScreen(s, out); // never leave the player's inventory screen open
        out.ensureInventoryClosed("emergency abort (container stuck open)");
        if (heldChanged) {
            out.log("warn", "emergency: restoring the held slot to " + originalHeld);
            out.setHeld(originalHeld);
        }
        // v4.5.0: the piece may be stranded in the staging slot - the
        // recovery sweep picks it up once the container situation clears
        if (armorMoved) {
            ItemView stagedNow = s.hotbar[hotbarE];
            if (stagedNow != null && stagedNow.isPresent()
                    && stagedNow.sameType(armorSnapshot)) {
                enqueueRecovery(armorIndex, hotbarE, stagedNow);
            }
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
        out.ensureInventoryClosed("flow reset: " + reason);
        // v4.5.0: a reset mid-flow can strand the staged piece (death, world
        // change) - when the piece is still tracked, the recovery sweep gets
        // it once the player is back and clickable. The snapshot here may be
        // null (reset is also called defensively); the handler-side world
        // change path passes the last known state through its own reset.
        if (armorMoved && armorIndex >= 0 && armorIndex <= 3) {
            out2log("flow reset with the " + PIECE_NAMES[armorIndex]
                    + " staged in hotbar slot " + (hotbarE + 1)
                    + " - if it is still there, re-equip it or let the recovery"
                    + " sweep handle it");
        }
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
