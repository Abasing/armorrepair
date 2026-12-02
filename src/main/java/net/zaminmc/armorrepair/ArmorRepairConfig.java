package net.zaminmc.armorrepair;

import java.io.File;

import net.minecraftforge.common.config.Configuration;

/**
 * config/armorrepair.cfg - v3.0.0 keys (older files are upgraded: unknown
 * old keys are ignored, missing new keys get the defaults below).
 *
 * Everything is documented in-game via the config comments; /armorrepair
 * status prints the effective values and /armorrepair reload re-reads them.
 */
public final class ArmorRepairConfig {

    public static boolean enabled = true;
    public static int thresholdPercent = 30;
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
    public static int retryCooldownTicks = 200;    // 10 s
    public static int checkIntervalTicks = 10;     // 2 s
    public static int verifyDelayTicks = 4;        // 200 ms (v3: was 6)
    public static int stepDelayTicks = 1;          // v3: was 3 (speed!)
    public static int settleTicks = 1;             // v3: was 3 (speed!)
    public static boolean humanize = true;
    public static int maxConsecutiveFailures = 3;
    public static int autoResumeTicks = 6000;      // 5 min
    /** After a chat-confirmed repair with no durability sync, guard the piece this long. */
    public static int assumedRepairedTicks = 6000; // 5 min
    /** Total debug: flow details in the log. */
    public static boolean debug = true;
    /** Total debug: log EVERY chat/system line the server sends. */
    public static boolean debugChat = true;
    /** Mirror the FULL flow narrative into the in-game chat. v3 default: false. */
    public static boolean echoToChat = false;
    /** Open the real inventory screen while the swap clicks run (like pressing E). */
    public static boolean guiAssist = true;

    // ---- v3.0.0 ------------------------------------------------------------

    /** "exe" = external helper drives the game (default, Abaser-style);
     *  "packet" = legacy mod-side clicks. */
    public static String inputMode = "exe";
    /** After a successful repair select the first hotbar splash potion of
     *  healing; fall back to the previously held slot. */
    public static boolean preferHealPotion = true;
    /** Show the minimal colored one-liners in chat (success/fail/warn). */
    public static boolean chatNotifications = true;

    private static File configFile;

    private ArmorRepairConfig() {
    }

    public static void init(File configDir) {
        configFile = new File(configDir, "armorrepair.cfg");
        load();
    }

    public static void load() {
        if (configFile == null) return;
        Configuration c = new Configuration(configFile);
        // Reading a category creates it with the comments; values default to
        // the field values above.
        enabled = c.getBoolean("enabled", "general", enabled,
                "Master switch for the automatic armor repair.");
        thresholdPercent = clamp(c.getInt("thresholdPercent", "general", thresholdPercent,
                1, 99,
                "Repair an armor piece when its remaining durability (in percent of the\n"
                + "maximum) drops to this value or below."), 1, 99);
        command = c.getString("command", "general", command,
                "The repair command sent to the server while the armor piece is held.");
        guiAssist = c.getBoolean("guiAssist", "general", guiAssist,
                "Open the real inventory screen (exactly like pressing E) while the swap\n"
                + "clicks run, and close it again afterwards - C16 OPEN_INVENTORY on open,\n"
                + "C0D CloseWindow(0) on close, the packet sequence a real player\n"
                + "produces. Servers like SkyPVP DROP window clicks that arrive without\n"
                + "an open inventory screen, so leave this on unless you are sure your\n"
                + "server accepts invisible clicks.");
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
        retryCooldownTicks = clamp(c.getInt("retryCooldownTicks", "timing", retryCooldownTicks,
                0, 72000,
                "After a failed attempt, wait this many ticks before retrying the same\n"
                + "armor piece."), 0, 72000);
        checkIntervalTicks = clamp(c.getInt("checkIntervalTicks", "timing", checkIntervalTicks,
                1, 1200, "Ticks between armor durability scans."), 1, 1200);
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
        maxConsecutiveFailures = clamp(c.getInt("maxConsecutiveFailures", "safety",
                maxConsecutiveFailures, 0, 100,
                "Pause auto-repair after this many consecutive failed flows (0 = never)."),
                0, 100);
        autoResumeTicks = clamp(c.getInt("autoResumeTicks", "safety", autoResumeTicks,
                0, 72000,
                "Auto-resume after a failure pause after this many ticks (0 = only via\n"
                + "/armorrepair on)."), 0, 72000);
        assumedRepairedTicks = clamp(c.getInt("assumedRepairedTicks", "safety",
                assumedRepairedTicks, 0, 72000,
                "After a repair the SERVER confirmed by chat but never synced\n"
                + "durability for (SkyPVP-style cores), leave the piece alone for this\n"
                + "many ticks so it is not repaired again every few seconds."), 0, 72000);
        debug = c.getBoolean("debug", "debug", debug,
                "Total debug: log every click (with packet parameters), every\n"
                + "verification and every state change to latest.log.");
        debugChat = c.getBoolean("debugChat", "debug", debugChat,
                "Total debug: log EVERY chat/system message the server sends, whether a\n"
                + "repair is running or not.");
        echoToChat = c.getBoolean("echoToChat", "debug", echoToChat,
                "Mirror the FULL flow narrative into the in-game chat. v3 default is\n"
                        + "false: the chat stays clean (see chatNotifications) and the\n"
                        + "narrative goes to the console / latest.log.");
        // ---- v3.0.0 ----
        inputMode = c.getString("inputMode", "general", inputMode,
                "v3.0.0 input architecture:\n"
                        + "  exe    - the external ArmorRepairHelper exe (unpacked and owned\n"
                        + "          by this mod, killed automatically when Minecraft exits)\n"
                        + "          performs every game-visible input by posting real window\n"
                        + "          messages into the Minecraft window: E key, hotbar digit\n"
                        + "          keys, chat typing. The vanilla client builds and sends\n"
                        + "          every packet itself - the mod never touches packets.\n"
                        + "  packet - legacy mode: the mod itself sends the swap/hold/chat\n"
                        + "          packets through the vanilla controller calls.\n"
                        + "If the exe cannot be started (non-Windows, antivirus), the mod\n"
                        + "falls back to packet mode for that flow and warns once.");
        if (!"exe".equalsIgnoreCase(inputMode) && !"packet".equalsIgnoreCase(inputMode)) {
            inputMode = "exe";
        }
        preferHealPotion = c.getBoolean("preferHealPotion", "general", preferHealPotion,
                "After a SUCCESSFUL repair, select the first hotbar slot holding a SPLASH\n"
                        + "potion of healing (only hotbar slots count - potions in the main\n"
                        + "inventory cannot be used mid-fight). If there is none, the\n"
                        + "previously held slot is selected instead.");
        chatNotifications = c.getBoolean("chatNotifications", "debug", chatNotifications,
                "Show minimal colored one-liners in the chat: repair success/failure and\n"
                        + "helper problems. Everything else goes to the console.");
        if (c.hasChanged()) c.save();
    }

    /** True when the external helper exe mode is selected. */
    public static boolean exeMode() {
        return "exe".equalsIgnoreCase(inputMode);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    public static RepairBrain.Settings buildSettings() {
        return new RepairBrain.Settings(enabled, thresholdPercent, command, successPattern,
                failurePatterns, repairTimeoutTicks, retryCooldownTicks, checkIntervalTicks,
                verifyDelayTicks, stepDelayTicks, settleTicks, humanize,
                maxConsecutiveFailures, autoResumeTicks, assumedRepairedTicks, guiAssist,
                exeMode(), preferHealPotion);
    }

    public static String summary() {
        return "enabled=" + enabled + " mode=" + inputMode + " threshold=" + thresholdPercent
                + "% command=\"" + command + "\" successPattern=\"" + successPattern
                + "\" timeout=" + repairTimeoutTicks + "t guiAssist=" + guiAssist
                + " preferHealPotion=" + preferHealPotion + " debug=" + debug
                + " debugChat=" + debugChat;
    }
}
