package net.zaminmc.armorrepair;

import java.io.File;

import net.minecraftforge.common.config.Configuration;

/**
 * config/armorrepair.cfg - v4.0.0 keys (older files are upgraded: unknown old
 * keys are ignored, missing new keys get the defaults below).
 *
 * v4.0.0 removed the automatic-repair keys (thresholdPercent,
 * checkIntervalTicks, retryCooldownTicks, maxConsecutiveFailures,
 * autoResumeTicks, assumedRepairedTicks, ...) - repairs are manual now, one
 * per keybind press, and a single cooldown covers them.
 *
 * Everything is documented in-game via the config comments; /armorrepair
 * status prints the effective values, /armorrepair debug toggles the verbose
 * console output at runtime and /armorrepair reload re-reads everything.
 */
public final class ArmorRepairConfig {

    public static boolean enabled = true;
    public static String command = "/repair hand";
    public static String successPattern =
            "(?i)(your item in hand has been repaired|has been repaired|repaired your)";
    public static String[] failurePatterns = {
            "do not have permission", "don't have permission",
            "no permission", "not permitted", "command.notpermitted",
            "permission denied", "insufficient permission",
            "unknown command", "invalid command", "unknown or incomplete command",
            "must be holding", "must hold", "nothing to repair",
            "cannot repair", "can't repair", "cannot afford", "not enough"};
    public static int repairTimeoutTicks = 160;    // 8 s upper bound
    /** v4.0.0: cooldown after every flow before the next manual repair. */
    public static int cooldownTicks = 20;          // 1 s
    public static int verifyDelayTicks = 4;        // 200 ms
    public static int stepDelayTicks = 1;
    public static int settleTicks = 1;
    public static boolean humanize = true;
    /** Packet-mode only: open the inventory screen around the swap clicks. */
    public static boolean guiAssist = true;

    /** v4.0.0: verbose flow logging to the console (default OFF - toggle
     *  at runtime with /armorrepair debug on|off). */
    public static boolean debug = false;
    /** Log EVERY chat/system line the server sends (implies debug noise). */
    public static boolean debugChat = false;
    /** Mirror the FULL flow narrative into the in-game chat. */
    public static boolean echoToChat = false;
    /** Show the minimal colored one-liners in chat (success/fail/warn). */
    public static boolean chatNotifications = true;

    /** v4.1.0: the repair key must be pressed TWICE within 500 ms to start
     *  a flow (double-Y safety against accidental triggers). Toggle at
     *  runtime with /armorrepair safety [on|off]. */
    public static boolean requireDoublePress = true;

    /** v4.3.0: the staging hotbar slot (1-9 as shown in game, default 3).
     *  The flow swaps the piece into THIS slot; when it holds an item, that
     *  item first moves to the last empty hotbar slot (announced in chat)
     *  and comes back after the re-equip. With NO empty hotbar slot the
     *  piece is swapped directly with the occupier (v4.3.1) - vanilla puts
     *  the occupier into the first free inventory slot and the outcome line
     *  names where it went. */
    public static int repairSlot = 3;
    /** v4.4.0 THE REPAIR MODE - one of "manual", "semi", "full":
     *  manual: Y stages + holds the most damaged piece; YOU repair it (macro
     *    key or chat) and it goes back on your body when the damage drops.
     *  semi: Y stages + holds and the flow then sends the repair command
     *    TWICE itself, then wears the piece back.
     *  full: like semi, and the flow also starts itself when armor falls
     *    under autoRepairBelow percent.
     *  Switch at runtime with /armorrepair mode manual|semi|full. */
    public static String mode = "manual";
    /** v4.3.0: how long the wear-back watch waits for the repair (ticks,
     *  20 = 1 s). After this, the piece is re-equipped per
     *  wearBackOnTimeout. */
    public static int repairWaitTicks = 200;   // 10 s
    /** v4.3.0: re-equip the piece when the watch times out without a repair
     *  (with a clear "NOT repaired" warning). Armor off the body mid-fight
     *  is worse than armor on it unrepaired. false = keep holding. */
    public static boolean wearBackOnTimeout = true;
    /** v4.3.0: start the flow automatically when the most damaged worn piece
     *  has LESS remaining durability than this percent (0 = off). FULL mode
     *  only - manual and semi never trigger themselves. */
    public static int autoRepairBelow = 30;
    /** v4.3.0: after an automatic flow that ended WITHOUT a confirmed repair,
     *  wait this many ticks before the next automatic one. */
    public static int autoRetryTicks = 600;    // 30 s
    /** v4.3.0: when the player is calm, hold-and-drop ONE empty glass bottle
     *  from the hotbar (the leftover of a drunk potion). Water bottles are
     *  potion items and are never touched. */
    public static boolean dropEmptyBottles = true;
    /** v4.4.3: drop the WHOLE empty-bottle stack in one op (not one item). */
    public static boolean dropWholeStack = true;

    /** "exe" = external helper drives the game (default, Abaser-style);
     *  "packet" = legacy mod-side clicks. */
    public static String inputMode = "exe";
    /** After a successful repair select the first hotbar splash potion of
     *  healing; unused since v4.2.2 - the hold-only flow never selects one. */
    public static boolean preferHealPotion = true;
    /** v4.0.0: block the player's own clicks/keys while a repair flow has
     *  its screens open (accidental drops and slot swaps become impossible;
     *  only ever active during a flow - normal screens are untouched). */
    public static boolean guardInput = true;
    /** v4.4.6 THE FLOW INPUT LOCK: while a PACKET-mode flow is grabbing
     *  armor (its click phases - the inventory open, the swap clicks, the
     *  wear-back), the player's keyboard and mouse are LOCKED. This is the
     *  fix for the live report "sometimes the inventory is left open for
     *  longer, and sometimes the armor is not equipped properly": stray
     *  input can no longer close the flow's screen mid-swap (reopen loops),
     *  swap a random slot with a digit, drop the hovered item with Q or
     *  corrupt the verification with a click. The send/watch phases (no
     *  screen) never lock, the exe mode keeps its own guard, a hard valve
     *  releases the input after 15 s no matter what, and Esc always bails
     *  out of the flow's screen. */
    public static boolean lockInputDuringFlow = true;

    /** v4.5.0 MANUAL-MODE PROFILING: when true, a MANUAL-mode flow replays
     *  the learned repair press - the repair command goes out automatically
     *  after the delay learned from the player's own presses (the median of
     *  the last samples, clamped; a second send after the gap catches the
     *  ghost-item race). When false nothing is replayed - but the profile
     *  STILL records every manual repair, so turning it on later starts
     *  from data it already has ("even when off the profiling should still
     *  improve it"). Only ever affects MANUAL mode; semi and full send
     *  their command by design. Persisted; runtime command:
     *  /armorrepair profile on|off|reset. */
    public static boolean manualProfile = true;

    // ---- v4.4.0: the AimHelper (the aim-assist feature) --------------------
    /** Whether the aim assist starts enabled (toggle in game with G,
     *  /aimhelper on|off). */
    public static boolean aimAssistEnabled = false;

    // ---- v4.4.0: the input QoL guards --------------------------------------
    /** The chat opens on the second T press inside a short window - a
     *  single accidental press opens nothing. The slash key and command
     *  links are untouched. */
    public static boolean doubleTapChat = true;
    /** Chests and ender chests open on the second right-click inside a
     *  short window - an accidental right-click never exposes the chest.
     *  Sneak-clicks (placing against a chest) work on the first click. */
    public static boolean doubleTapChests = true;
    /** The cinematic (smooth) camera is forced back off the moment anything
     *  turns it on - the F8-style toggle and other mods included. */
    public static boolean blockCinematic = true;

    // ---- v4.6.0: the BowHelper ---------------------------------------------
    /** Whether the bow helper starts enabled (runtime: /bowhelper on|off).
     *  The activation key is a rebindable keybind (default Left Ctrl). */
    public static boolean bowHelperEnabled = true;
    /** "fresh" repeats the most recent valid manual draw of this session;
     *  "best" repeats the stored duration below. (With no reliable
     *  client-side boost evaluation, Best currently stores the latest
     *  recording too - the evaluation is deliberately out of scope.) */
    public static String bowHelperMode = "fresh";
    /** Best's stored draw duration in ms (-1 = none). Persisted on every
     *  valid recording, so Best survives restarts and world changes. */
    public static int bowHelperBestMs = -1;

    private static File configFile;
    /** The game's config directory (v4.1.0: the helper exe unpacks into
     *  <configDir>/armorrepair/ instead of a temp dir). */
    private static File configDir;
    private static Configuration cached;
    /** v4.5.0: the separate profile file (config/armorrepair-profile.cfg). */
    private static File profileFile;

    private ArmorRepairConfig() {
    }

    public static void init(File dir) {
        configDir = dir;
        configFile = new File(dir, "armorrepair.cfg");
        profileFile = new File(dir, "armorrepair-profile.cfg");
        load();
    }

    /** The game's config directory (or null before init). */
    public static File getConfigDir() {
        return configDir;
    }

    public static void load() {
        if (configFile == null) return;
        Configuration c = new Configuration(configFile);
        cached = c;
        // Reading a category creates it with the comments; values default to
        // the field values above.
        enabled = c.getBoolean("enabled", "general", enabled,
                "Master switch for the repair keybind and /armorrepair repair.");
        command = c.getString("command", "general", command,
                "The repair command sent by a MACRO KEY press (default TAB) while the\n"
                + "armor piece is held - your manual repair key. v4.2.2: the automatic\n"
                + "flow itself NEVER sends this command: it only moves the piece into\n"
                + "an empty hotbar slot and holds it - YOU repair it (macro key or chat)\n"
                + "and re-equip it.");
        cooldownTicks = clamp(c.getInt("cooldownTicks", "general", cooldownTicks,
                0, 1200,
                "v4.0.0: after every repair flow (success or failure), wait this many\n"
                + "ticks (20 = 1 second) before the next keybind press can start one.\n"
                + "Together with the press-draining keybind this is the anti-spam\n"
                + "protection: hammered or held keys never queue a burst of flows."),
                0, 1200);
        guiAssist = c.getBoolean("guiAssist", "general", guiAssist,
                "Packet-mode only: open the real inventory screen (exactly like\n"
                + "pressing E) while the swap clicks run, and close it again\n"
                + "afterwards - C16 OPEN_INVENTORY on open, C0D CloseWindow(0) on\n"
                + "close, the packet sequence a real player produces. Servers like\n"
                + "SkyPVP DROP window clicks that arrive without an open inventory\n"
                + "screen, so leave this on unless you are sure your server accepts\n"
                + "invisible clicks.");
        inputMode = c.getString("inputMode", "general", inputMode,
                "v3.0.0 input architecture:\n"
                        + "  exe    - the external ArmorRepairHelper exe (unpacked and owned\n"
                        + "          by this mod, killed automatically when Minecraft exits)\n"
                        + "          performs every game-visible input by posting real window\n"
                        + "          messages into the Minecraft window: E key, hotbar digit\n"
                        + "          keys; the repair command goes out on one macro key press.\n"
                        + "          every packet itself - the mod never touches packets.\n"
                        + "  packet - legacy mode: the mod itself sends the swap/hold/chat\n"
                        + "          packets through the vanilla controller calls.\n"
                        + "If the exe cannot be started (non-Windows, antivirus), the mod\n"
                        + "falls back to packet mode for that flow and warns once.");
        if (!"exe".equalsIgnoreCase(inputMode) && !"packet".equalsIgnoreCase(inputMode)) {
            inputMode = "exe";
        }
        requireDoublePress = c.getBoolean("requireDoublePress", "general", requireDoublePress,
                "v4.1.0 double-press safety: the repair key (default Y) must be pressed\n"
                        + "TWICE within half a second before a repair flow starts - a single\n"
                        + "accidental press (mid-fight, reaching for another key) does\n"
                        + "nothing. The first press of a pair shows one gray hint line.\n"
                        + "Toggle at runtime with /armorrepair safety on|off.");
        repairSlot = clamp(c.getInt("repairSlot", "general", repairSlot,
                1, 9,
                "v4.4.2: the hotbar slot the repair flow uses (1-9 as shown in game,\n"
                        + "default 3). The most damaged piece is swapped into THIS slot while\n"
                        + "it is empty; when it holds an item, the LAST FREE hotbar slot\n"
                        + "stages instead and the item stays exactly where it is (v4.4.2:\n"
                        + "the flow never moves an existing hotbar item). With no free\n"
                        + "hotbar slot the request is refused before anything is clicked."), 1, 9);
        mode = c.getString("mode", "general", mode,
                "v4.4.0 THE REPAIR MODE - one of:\n"
                        + "  manual - the repair key (default Y) puts the most damaged piece\n"
                        + "           into the repair slot and holds it; YOU press the macro\n"
                        + "           key (default TAB) to repair it and the mod wears it back\n"
                        + "           automatically as soon as the damage drops.\n"
                        + "  semi   - the repair key stages and holds the piece, then the mod\n"
                        + "           sends the repair command TWICE itself and wears the piece\n"
                        + "           back when the repair lands.\n"
                        + "  full   - like semi, and the flow also starts itself when the most\n"
                        + "           damaged worn piece falls under autoRepairBelow percent.\n"
                        + "Switch at runtime with /armorrepair mode manual|semi|full.");
        if (!"manual".equalsIgnoreCase(mode) && !"semi".equalsIgnoreCase(mode)
                && !"full".equalsIgnoreCase(mode)) {
            mode = "manual";
        }
        repairWaitTicks = clamp(c.getInt("repairWaitTicks", "timing", repairWaitTicks,
                60, 1200,
                "v4.3.0: how long the wear-back watch waits for your repair (ticks,\n"
                        + "20 = 1 s; default 200 = 10 s) before the piece is re-equipped per\n"
                        + "wearBackOnTimeout."), 60, 1200);
        wearBackOnTimeout = c.getBoolean("wearBackOnTimeout", "general", wearBackOnTimeout,
                "v4.3.0: when the watch times out without a repair, the piece is\n"
                        + "re-equipped anyway with a clear 'NOT repaired' warning - you never\n"
                        + "fight without armor because a repair did not happen. Set false to\n"
                        + "keep holding the piece instead (the v4.2.2 behaviour).");
        autoRepairBelow = clamp(c.getInt("autoRepairBelow", "general", autoRepairBelow,
                0, 99,
                "v4.4.0: FULL mode only - start the repair flow automatically when the\n"
                        + "most damaged worn piece has LESS remaining durability than this\n"
                        + "percent (default 30). A chat hint names the piece and the staging\n"
                        + "slot BEFORE anything is swapped. 0 = off. Manual and semi never\n"
                        + "trigger themselves."), 0, 99);
        autoRetryTicks = clamp(c.getInt("autoRetryTicks", "timing", autoRetryTicks,
                0, 12000,
                "v4.3.0: after an automatic flow that ended WITHOUT a confirmed repair,\n"
                        + "wait this many ticks before the next automatic one (default 600 =\n"
                        + "30 s) - so a fight never turns into a swap/hold/timeout loop."), 0, 12000);
        dropEmptyBottles = c.getBoolean("dropEmptyBottles", "general", dropEmptyBottles,
                "v4.3.0: when you are calm (no attacks, item uses or damage for a couple\n"
                        + "of seconds), the mod holds ONE empty glass bottle from the hotbar\n"
                        + "and drops it - the leftover of a drunk potion, without you ever\n"
                        + "opening the inventory. Your held item is restored right after.\n"
                        + "v4.4.3: a successful drop re-arms after a short gap, so every\n"
                        + "bottle slot in the hotbar clears within the same calm window.\n"
                        + "Potions are NEVER dropped (a water bottle is a potion item, not a\n"
                        + "bottle). Set false to keep the bottles.");
        dropWholeStack = c.getBoolean("dropWholeStack", "general", dropWholeStack,
                "v4.4.3: drop the WHOLE empty-bottle stack in one op instead of one\n"
                        + "item: the packet path sends the vanilla C07 DROP_ALL_ITEMS packet\n"
                        + "(the exact Ctrl+Q code path) and the exe path taps the drop key\n"
                        + "until the slot is empty. Set false for the old one-item-per-op\n"
                        + "behaviour.");
        preferHealPotion = c.getBoolean("preferHealPotion", "general", preferHealPotion,
                "Unused since v4.2.2 (kept for compatibility): the hold-only flow ends\n"
                        + "with the piece HELD in the staging slot and never selects a potion.");
        guardInput = c.getBoolean("guardInput", "general", guardInput,
                "v4.0.0: while a repair flow has the inventory screen open,\n"
                        + "block YOUR clicks and keys on that screen - an accidental click\n"
                        + "can never drop or relocate items mid-flow. The block is only ever\n"
                        + "active while a flow runs; screens you open yourself are untouched.\n"
                        + "The helper's own key presses are exempted.");
        lockInputDuringFlow = c.getBoolean("lockInputDuringFlow", "general",
                lockInputDuringFlow,
                "v4.4.6: while the flow is grabbing armor (inventory open, swap\n"
                        + "clicks running) YOUR keyboard and mouse are locked - the stray\n"
                        + "key or click that used to close the screen mid-swap, swap a\n"
                        + "random slot or corrupt the re-equip verification cannot happen\n"
                        + "anymore. The send/watch phases (no screen) never lock, the input\n"
                        + "self-releases after 15 s no matter what, and Esc always bails.");
        manualProfile = c.getBoolean("manualProfile", "general", manualProfile,
                "v4.5.0 MANUAL-MODE PROFILING (only affects the 'manual' repair\n"
                        + "mode): the mod watches how YOU repair - the delay between the\n"
                        + "piece being staged and your repair key press - and, with this\n"
                        + "on, the NEXT manual repair replays that learned press\n"
                        + "automatically (the same command after the same delay, plus a\n"
                        + "second send when the first hits the ghost-item race). Manual\n"
                        + "mode becomes slight-auto, tuned to YOUR rhythm. Even with this\n"
                        + "off the profile KEEPS LEARNING - every manual repair is\n"
                        + "recorded - so switching on later starts from data it already\n"
                        + "has. The samples live in config/armorrepair-profile.cfg and\n"
                        + "survive restarts; /armorrepair profile reset clears them.\n"
                        + "Runtime: /armorrepair profile on|off.");
        aimAssistEnabled = c.getBoolean("enabled", "aimhelper", aimAssistEnabled,
                "v4.4.0: whether the AimHelper (the aim-assist feature) starts enabled.\n"
                        + "Toggle in game with G or /aimhelper on|off.");
        doubleTapChat = c.getBoolean("doubleTapChat", "qol", doubleTapChat,
                "v4.4.0: the chat (T key) opens on the SECOND press inside a short\n"
                        + "window - a single accidental press opens nothing. The slash key\n"
                        + "and clickable command links open the chat on the first press\n"
                        + "like always. Toggle at runtime with /armorrepair qol chat on|off.");
        doubleTapChests = c.getBoolean("doubleTapChests", "qol", doubleTapChests,
                "v4.4.0: chests, trapped chests and ender chests open on the SECOND\n"
                        + "right-click inside a short window - an accidental right-click\n"
                        + "mid-fight never exposes the chest. Sneak-clicks (placing blocks\n"
                        + "against a chest) work on the first click like always. Hold-clicks\n"
                        + "never open. Toggle at runtime with /armorrepair qol chests on|off.");
        blockCinematic = c.getBoolean("blockCinematic", "qol", blockCinematic,
                "v4.4.0: the cinematic (smooth) camera is forced back off the moment\n"
                        + "anything turns it on - the smooth-camera key and other mods\n"
                        + "included, so an accidental press can never slow your camera\n"
                        + "mid-fight. Set false when you actually want cinematic mode.");
        bowHelperEnabled = c.getBoolean("enabled", "bowhelper", bowHelperEnabled,
                "v4.6.0: whether the BowHelper starts enabled - it records your\n"
                        + "manual bow draws and, while the activation key (default Left\n"
                        + "Ctrl, rebindable) is held together with a held bow, repeats\n"
                        + "the recorded draw duration automatically: the helper exe\n"
                        + "presses and releases the REAL right mouse button for exactly\n"
                        + "the recorded time, at your own observed rhythm. Your aim and\n"
                        + "camera are never touched. Every burst is armed by one manual\n"
                        + "draw (the key alone never fires). Runtime: /bowhelper on|off.");
        bowHelperMode = c.getString("mode", "bowhelper", bowHelperMode,
                "v4.6.0: the BowHelper mode - one of:\n"
                        + "  fresh - repeat the most recent valid manual draw of this\n"
                        + "          session; every new manual recording replaces it.\n"
                        + "  best  - repeat the stored duration (persisted across\n"
                        + "          restarts; with no reliable client-side boost\n"
                        + "          evaluation it currently stores the latest recording).\n"
                        + "Switch at runtime with /bowhelper mode fresh|best.");
        if (!"fresh".equalsIgnoreCase(bowHelperMode)
                && !"best".equalsIgnoreCase(bowHelperMode)) {
            bowHelperMode = "fresh";
        }
        bowHelperBestMs = clamp(c.getInt("bestDrawMs", "bowhelper", bowHelperBestMs,
                -1, 15000,
                "v4.6.0: Best's stored draw duration in ms (-1 = none). Persisted\n"
                        + "on every valid recording; /bowhelper reset clears it."), -1, 15000);
        successPattern = c.getString("successPattern", "detection", successPattern,
                "Unused since v4.2.2 (kept for compatibility): the hold-only flow sends\n"
                + "no command, so no server reply is matched.");
        failurePatterns = c.getStringList("failurePatterns", "detection", failurePatterns,
                "Unused since v4.2.2 (kept for compatibility): the hold-only flow sends\n"
                + "no command, so no server reply is matched.");
        repairTimeoutTicks = clamp(c.getInt("repairTimeoutTicks", "timing", repairTimeoutTicks,
                20, 1200,
                "Unused since v4.2.2 (kept for compatibility): the hold-only flow waits\n"
                + "for no server reply."),
                20, 1200);
        verifyDelayTicks = clamp(c.getInt("verifyDelayTicks", "timing", verifyDelayTicks,
                1, 100,
                "Ticks to wait after a click before trusting the server-synced inventory\n"
                + "view (rejections arrive as a resync 1-2 ticks after the click)."), 1, 100);
        stepDelayTicks = clamp(c.getInt("stepDelayTicks", "timing", stepDelayTicks,
                0, 100, "Small pause between flow steps - looks human, leaves room for syncs."),
                0, 100);
        settleTicks = clamp(c.getInt("settleTicks", "timing", settleTicks, 0, 100,
                "Pause between the swap and the held-item selection inside the flow."), 0, 100);
        humanize = c.getBoolean("humanize", "timing", humanize,
                "Add 0-2 ticks of random jitter to every wait.");
        debug = c.getBoolean("debug", "debug", debug,
                "Verbose flow logging: every click (with packet parameters), every\n"
                + "verification and every state change to the console / latest.log.\n"
                + "Default OFF - the console stays clean; toggle at runtime with\n"
                + "/armorrepair debug on|off.");
        debugChat = c.getBoolean("debugChat", "debug", debugChat,
                "Log EVERY chat/system message the server sends, whether a repair is\n"
                + "running or not. Only meaningful with debug on.");
        echoToChat = c.getBoolean("echoToChat", "debug", echoToChat,
                "Mirror the FULL flow narrative into the in-game chat. Default is\n"
                + "false: the chat stays clean (see chatNotifications) and the\n"
                + "narrative goes to the console / latest.log.");
        chatNotifications = c.getBoolean("chatNotifications", "debug", chatNotifications,
                "Show minimal colored one-liners in the chat: repair success/failure and\n"
                + "helper problems. Everything else goes to the console.");
        // v4.4.0: the AimHelper's settings and ignore list live in the same
        // file, in the "aimhelper" category
        net.zaminmc.armorrepair.aim.AimHelper.config.load(c);
        if (c.hasChanged()) c.save();
    }

    /**
     * Runtime toggle for /armorrepair debug [on|off]: flips both debug keys and
     * persists them to the config file.
     */
    public static void setDebug(boolean on) {
        debug = on;
        debugChat = on;
        if (cached != null) {
            cached.get("debug", "debug", false, "verbose flow logging").set(on);
            cached.get("debug", "debugChat", false, "log every chat line").set(on);
            cached.save();
        }
    }

    /**
     * Runtime toggle for /armorrepair safety [on|off]: the double-press
     * requirement, persisted to the config file.
     */
    public static void setSafety(boolean on) {
        requireDoublePress = on;
        if (cached != null) {
            cached.get("general", "requireDoublePress", true,
                    "double-press safety").set(on);
            cached.save();
        }
    }

    /**
     * v4.4.0 runtime switch for /armorrepair mode [manual|semi|full]:
     * validates the name and persists it to the config file.
     *
     * @return true when the name was valid and applied
     */
    public static boolean setMode(String name) {
        String m = name == null ? null : name.toLowerCase();
        if (!"manual".equals(m) && !"semi".equals(m) && !"full".equals(m)) {
            return false;
        }
        mode = m;
        if (cached != null) {
            cached.get("general", "mode", "manual", "repair mode").set(m);
            cached.save();
        }
        return true;
    }

    /** True when the external helper exe mode is selected. */
    public static boolean exeMode() {
        return "exe".equalsIgnoreCase(inputMode);
    }

    /**
     * The live Forge Configuration for the AimHelper's saves (null before
     * init - every caller guards it).
     */
    public static Configuration getConfigFile() {
        return cached;
    }

    /**
     * v4.4.0 runtime switch for the aim assist (G key, /aimhelper on|off):
     * persisted to the config file immediately.
     */
    public static void setAimAssistEnabled(boolean on) {
        aimAssistEnabled = on;
        if (cached != null) {
            cached.get("aimhelper", "enabled", false,
                    "whether the aim assist starts enabled").set(on);
            cached.save();
        }
    }

    /**
     * v4.5.0 runtime switch for /armorrepair profile on|off: persisted to
     * the config file. The brain picks it up on the next reload (the
     * command handler triggers one).
     */
    public static void setManualProfile(boolean on) {
        manualProfile = on;
        if (cached != null) {
            cached.get("general", "manualProfile", true,
                    "manual-mode profiling").set(on);
            cached.save();
        }
    }

    /**
     * v4.5.0: load the manual-mode profile from
     * config/armorrepair-profile.cfg (missing file = empty profile; a
     * hand-edited file can never crash the game - every read is guarded).
     */
    public static ManualProfile loadManualProfile() {
        if (profileFile == null) return new ManualProfile();
        try {
            Configuration c = new Configuration(profileFile);
            int[] delays = c.get("profile", "delays",
                    new int[0], "learned hold->repair delays (ticks, oldest first)").getIntList();
            String[] sources = c.get("profile", "sources",
                    new String[0], "parallel source tags (macro|chat)").getStringList();
            int ema = c.get("profile", "emaTicks", -1,
                    "exponential average delay (ticks)").getInt();
            int replays = c.get("profile", "replaysSent", 0,
                    "how often the learned press was replayed").getInt();
            int successes = c.get("profile", "replaySuccesses", 0,
                    "how often the replay actually repaired").getInt();
            int keys = c.get("profile", "playerSamples", 0,
                    "samples from real macro-key presses").getInt();
            int chats = c.get("profile", "chatSamples", 0,
                    "samples from typed chat repairs").getInt();
            return ManualProfile.load(delays, sources, ema, replays, successes,
                    keys, chats);
        } catch (Throwable t) {
            ArmorRepair.LOGGER.warn("[profile] could not read "
                    + profileFile.getName() + " - starting with an empty profile");
            return new ManualProfile();
        }
    }

    /**
     * v4.5.0: persist the profile (called whenever a sample landed or a
     * replay was counted - the file is tiny, the write is cheap).
     */
    public static void saveManualProfile(ManualProfile p) {
        if (profileFile == null || p == null) return;
        try {
            Configuration c = new Configuration(profileFile);
            c.get("profile", "delays", new int[0],
                    "learned hold->repair delays (ticks, oldest first)")
                    .set(p.saveDelays());
            c.get("profile", "sources", new String[0],
                    "parallel source tags (macro|chat)").set(p.saveSources());
            c.get("profile", "emaTicks", -1,
                    "exponential average delay (ticks)").set(p.emaDelayTicks());
            c.get("profile", "replaysSent", 0,
                    "how often the learned press was replayed").set(p.replaysSent);
            c.get("profile", "replaySuccesses", 0,
                    "how often the replay actually repaired").set(p.replaySuccesses);
            c.get("profile", "playerSamples", 0,
                    "samples from real macro-key presses").set(p.playerSamples);
            c.get("profile", "chatSamples", 0,
                    "samples from typed chat repairs").set(p.chatSamples);
            if (c.hasChanged()) c.save();
        } catch (Throwable t) {
            ArmorRepair.LOGGER.warn("[profile] could not save "
                    + profileFile.getName());
        }
    }

    /**
     * v4.6.0 runtime switch for /bowhelper on|off: persisted to the config
     * file immediately.
     */
    public static void setBowHelperEnabled(boolean on) {
        bowHelperEnabled = on;
        if (cached != null) {
            cached.get("bowhelper", "enabled", true,
                    "whether the BowHelper starts enabled").set(on);
            cached.save();
        }
    }

    /**
     * v4.6.0 runtime switch for /bowhelper mode fresh|best: validates the
     * name and persists it to the config file.
     *
     * @return true when the name was valid and applied
     */
    public static boolean setBowHelperMode(String name) {
        String m = name == null ? null : name.toLowerCase();
        if (!"fresh".equals(m) && !"best".equals(m)) {
            return false;
        }
        bowHelperMode = m;
        if (cached != null) {
            cached.get("bowhelper", "mode", "fresh", "BowHelper mode").set(m);
            cached.save();
        }
        return true;
    }

    /**
     * v4.6.0: persist Best's stored draw duration (called on every valid
     * recording and on /bowhelper reset; -1 clears it).
     */
    public static void setBowHelperBest(long durationMs) {
        bowHelperBestMs = (int) Math.max(-1, Math.min(15000, durationMs));
        if (cached != null) {
            cached.get("bowhelper", "bestDrawMs", -1,
                    "Best's stored draw duration in ms (-1 = none)")
                    .set(bowHelperBestMs);
            cached.save();
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    public static RepairBrain.Settings buildSettings() {
        int modeConst = "semi".equalsIgnoreCase(mode) ? RepairBrain.MODE_SEMI
                : "full".equalsIgnoreCase(mode) ? RepairBrain.MODE_FULL
                : RepairBrain.MODE_MANUAL;
        return new RepairBrain.Settings(enabled, command, successPattern, failurePatterns,
                repairTimeoutTicks, cooldownTicks, verifyDelayTicks, stepDelayTicks,
                settleTicks, humanize, guiAssist, exeMode(), preferHealPotion,
                Math.max(1, Math.min(9, repairSlot)) - 1, true, repairWaitTicks,
                wearBackOnTimeout, autoRepairBelow, autoRetryTicks, dropEmptyBottles,
                dropWholeStack,
                modeConst, RepairMacro.MACRO.getKeyCode(), manualProfile);
    }

    public static String summary() {
        return "enabled=" + enabled + " mode=" + mode + " command=\"" + command
                + "\" cooldown=" + cooldownTicks + "t timeout=" + repairTimeoutTicks
                + "t guiAssist=" + guiAssist + " guardInput=" + guardInput
                + " lockInput=" + lockInputDuringFlow
                + " manualProfile=" + manualProfile
                + " doublePress=" + requireDoublePress
                + " repairSlot=" + repairSlot
                + " repairWait=" + repairWaitTicks + "t wearBackOnTimeout=" + wearBackOnTimeout
                + " autoBelow=" + autoRepairBelow + "% autoRetry=" + autoRetryTicks + "t"
                + " dropEmptyBottles=" + dropEmptyBottles
                + " dropWholeStack=" + dropWholeStack
                + " qol[chat=" + doubleTapChat + " chests=" + doubleTapChests
                + " cinematic=" + blockCinematic + "]"
                + " bow[" + bowHelperEnabled + ", " + bowHelperMode
                + ", best=" + bowHelperBestMs + "ms]"
                + " debug=" + debug;
    }
}
