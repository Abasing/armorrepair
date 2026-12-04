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

    /** "exe" = external helper drives the game (default, Abaser-style);
     *  "packet" = legacy mod-side clicks. */
    public static String inputMode = "exe";
    /**
     * v4.3.0 reserveHotbar: reserve ONE hotbar slot (1-9) as the dedicated
     * staging slot for the armor piece. The flow then swaps the armor with
     * THAT slot even when it is occupied - vanilla mode-2 moves whatever was
     * in it to the first free inventory slot (the swap back puts the armor
     * in, the reserved slot ends empty). 0 = off (default: the flow requires
     * an EMPTY hotbar slot exactly like v4.0-4.2). Set with
     * /armorrepair reserve [1-9|off].
     */
    public static int reserveHotbarSlot = 0;
    /**
     * v4.3.0 "Against The Odds": when everything worked but the REPAIR
     * itself failed (the server refused the command, denied permission or
     * never replied), the flow does NOT re-wear the damaged piece - it
     * keeps holding it in the staging hotbar slot, prints ONE clean red
     * chat line, and stops. The player repairs and re-equips manually from
     * that point. Default ON (it only changes the failure path; /armorrepair
     * test still rolls back). Toggle with /armorrepair hold [on|off].
     */
    public static boolean holdOnRepairFailure = true;
    /** After a successful repair select the first hotbar splash potion of
     *  healing; fall back to the previously held slot. */
    public static boolean preferHealPotion = true;
    /** v4.0.0: block the player's own clicks/keys while a repair flow has
     *  its screens open (accidental drops and slot swaps become impossible;
     *  only ever active during a flow - normal screens are untouched). */
    public static boolean guardInput = true;

    private static File configFile;
    /** The game's config directory (v4.1.0: the helper exe unpacks into
     *  <configDir>/armorrepair/ instead of a temp dir). */
    private static File configDir;
    private static Configuration cached;

    private ArmorRepairConfig() {
    }

    public static void init(File dir) {
        configDir = dir;
        configFile = new File(dir, "armorrepair.cfg");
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
                "The repair command sent to the server while the armor piece is held.");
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
        reserveHotbarSlot = clamp(c.getInt("reserveHotbarSlot", "general", reserveHotbarSlot,
                0, 9,
                "v4.3.0 reserveHotbar: reserve ONE hotbar slot (1-9) as the dedicated\n"
                        + "staging slot for the armor piece during a repair. The flow swaps\n"
                        + "the armor with that slot EVEN WHEN IT HOLDS AN ITEM - vanilla\n"
                        + "moves the displaced item to the first free inventory slot (hotbar\n"
                        + "scanned first) and the swap-back leaves the reserved slot empty.\n"
                        + "0 = off (default): a free EMPTY hotbar slot is required, exactly\n"
                        + "like before. When the reserved slot holds an item at least one\n"
                        + "other empty inventory slot must exist - the flow refuses cleanly\n"
                        + "with a full inventory. Set at runtime with\n"
                        + "/armorrepair reserve [1-9|off]."),
                0, 9);
        holdOnRepairFailure = c.getBoolean("holdOnRepairFailure", "general",
                holdOnRepairFailure,
                "v4.3.0 'Against The Odds': when the flow worked up to the repair command\n"
                        + "but the REPAIR itself failed (server refusal, permission denial,\n"
                        + "no reply within the timeout), the piece is NOT re-worn - the flow\n"
                        + "keeps HOLDING it in the staging hotbar slot, prints one clean red\n"
                        + "chat line and stops; you repair and re-equip manually from there.\n"
                        + "Earlier failures (helper death, hover/swap problems) still roll\n"
                        + "back exactly as before, and /armorrepair test still rolls back.\n"
                        + "Toggle at runtime with /armorrepair hold [on|off].");
        preferHealPotion = c.getBoolean("preferHealPotion", "general", preferHealPotion,
                "After a SUCCESSFUL repair, select the first hotbar slot holding a SPLASH\n"
                        + "potion of healing (only hotbar slots count - potions in the main\n"
                        + "inventory cannot be used mid-fight). If there is none, the\n"
                        + "previously held slot is selected instead.");
        guardInput = c.getBoolean("guardInput", "general", guardInput,
                "v4.0.0: while a repair flow has the inventory screen open,\n"
                        + "block YOUR clicks and keys on that screen - an accidental click\n"
                        + "can never drop or relocate items mid-flow. The block is only ever\n"
                        + "active while a flow runs; screens you open yourself are untouched.\n"
                        + "The helper's own key presses are exempted.");
        successPattern = c.getString("successPattern", "detection", successPattern,
                "Regex matched (case-insensitive) against every server chat line while a\n"
                + "repair is pending. A match confirms success immediately - this is how the\n"
                + "SKYPVP line \"Your item in hand has been repaired.\" is detected.\n"
                + "Empty string disables reply detection (the 8 s timeout is the fallback).");
        failurePatterns = c.getStringList("failurePatterns", "detection", failurePatterns,
                "Case-insensitive substrings that mark a refusal reply; the flow rolls\n"
                + "back immediately instead of waiting for the timeout. The permission\n"
                + "entries (command.notPermitted, no permission, ...) also make\n"
                + "/armorrepair test report a PASS when the account lacks the repair\n"
                + "permission (e.g. an alt account).");
        repairTimeoutTicks = clamp(c.getInt("repairTimeoutTicks", "timing", repairTimeoutTicks,
                20, 1200,
                "How long to wait for the server's reply, in ticks (20 = 1 second)."),
                20, 1200);
        verifyDelayTicks = clamp(c.getInt("verifyDelayTicks", "timing", verifyDelayTicks,
                1, 100,
                "Ticks to wait after a click before trusting the server-synced inventory\n"
                + "view (rejections arrive as a resync 1-2 ticks after the click)."), 1, 100);
        stepDelayTicks = clamp(c.getInt("stepDelayTicks", "timing", stepDelayTicks,
                0, 100, "Small pause between flow steps - looks human, leaves room for syncs."),
                0, 100);
        settleTicks = clamp(c.getInt("settleTicks", "timing", settleTicks, 0, 100,
                "Pause between selecting the armor and sending the command, and after\n"
                + "the server's confirmation."), 0, 100);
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
     * Runtime setter for /armorrepair reserve [1-9|off]: persists to the
     * config file. 0 = off.
     */
    public static void setReservedSlot(int slot) {
        reserveHotbarSlot = clamp(slot, 0, 9);
        if (cached != null) {
            cached.get("general", "reserveHotbarSlot", 0,
                    "reserved hotbar staging slot (0 = off, 1-9 = hotbar slot)")
                    .set(reserveHotbarSlot);
            cached.save();
        }
    }

    /**
     * Runtime toggle for /armorrepair hold [on|off]: the v4.3.0
     * hold-on-repair-failure behaviour, persisted to the config file.
     */
    public static void setHoldOnFailure(boolean on) {
        holdOnRepairFailure = on;
        if (cached != null) {
            cached.get("general", "holdOnRepairFailure", true,
                    "hold the piece on a failed repair (Against The Odds)").set(on);
            cached.save();
        }
    }

    /** True when the external helper exe mode is selected. */
    public static boolean exeMode() {
        return "exe".equalsIgnoreCase(inputMode);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    public static RepairBrain.Settings buildSettings() {
        return new RepairBrain.Settings(enabled, command, successPattern, failurePatterns,
                repairTimeoutTicks, cooldownTicks, verifyDelayTicks, stepDelayTicks,
                settleTicks, humanize, guiAssist, exeMode(), preferHealPotion,
                reserveHotbarSlot, holdOnRepairFailure);
    }

    public static String summary() {
        return "enabled=" + enabled + " mode=" + inputMode + " command=\"" + command
                + "\" cooldown=" + cooldownTicks + "t timeout=" + repairTimeoutTicks
                + "t guiAssist=" + guiAssist + " preferHealPotion=" + preferHealPotion
                + " reserve=" + (reserveHotbarSlot > 0 ? "hotbar " + reserveHotbarSlot : "off")
                + " holdOnFailure=" + holdOnRepairFailure
                + " guardInput=" + guardInput + " doublePress=" + requireDoublePress
                + " debug=" + debug;
    }
}
