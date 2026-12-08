package net.zaminmc.armorrepair;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.zaminmc.armorrepair.helper.HelperBridge;

/**
 * /armorrepair [status|repair|debug|safety|on|off|test|reload|restart] -
 * client-side control command. ("/repairarmor ..." is registered as an
 * alias and works exactly the same.)
 *
 *   status  (default) show state, keybind, input mode, helper exe, config
 *   repair  v4.0.0: trigger ONE repair flow now - the same thing the keybind
 *           does (the most damaged piece, 100% pieces are never touched)
 *   mode    v4.4.0: show or switch the repair mode - "manual" (Y stages +
 *           holds; YOU repair with the macro key, the mod wears the piece
 *           back), "semi" (Y stages + holds + the mod sends the repair
 *           command twice itself, then wears the piece back), "full" (like
 *           semi, plus the flow starts itself under autoRepairBelow%).
 *           Persisted to the config.
 *   qol     v4.4.0: show or toggle the input QoL guards - "chat" (the chat
 *           opens on a double-tap of T), "chests" (chests/ender chests open
 *           on a double right-click), "cinematic" (the cinematic camera is
 *           forced off). Persisted to the config.
 *   debug   v4.0.0: toggle the verbose console logging (debug + debugChat),
 *           persisted to the config; "debug on" / "debug off" set it
 *           explicitly. Default is off - the console stays clean.
 *   profile v4.5.0: the MANUAL-mode profiling - no arguments shows the
 *           learned profile (samples, learned delay, replay success rate),
 *           "on"/"off" toggles the replay (the profile keeps learning even
 *           when off), "reset" forgets everything. Persisted.
 *   log     v4.5.0: print the path of the client-side debug log file
 *           (logs/armorrepair-latest.log + the dated .gz history archives).
 *   safety  v4.1.0: toggle the double-press requirement (default ON: the
 *           repair key must be pressed TWICE within half a second - a
 *           single accidental press does nothing). "safety on" /
 *           "safety off" set it explicitly. Persisted to the config.
 *   on/off  enable or disable the repair keybind and /armorrepair repair
 *   test    run ONE narrated repair flow NOW on the most-damaged equipped
 *           piece and print a PASS/FAIL verdict. A server PERMISSION denial
 *           counts as a PASS: it proves the whole chain works - the account
 *           just lacks the repair permission.
 *   diagnose v4.3.0: the SAFE cursor-only diagnostic. Runs the repair
 *           flow's exact coordinate pipeline against the helmet slot
 *           (container slot 5), moves the REAL Windows cursor there and
 *           reports the whole chain in the log under [AR-DIAG]. It NEVER
 *           presses a digit, swaps an item, sends /repair hand or changes
 *           the selected hotbar slot - nothing can be repaired or moved.
 *   reload  re-read config/armorrepair.cfg
 *   restart (v3.0.0) restart the ArmorRepairHelper exe
 */
public class ArmorRepairCommand extends CommandBase {

    private final ArmorRepair mod;

    public ArmorRepairCommand(ArmorRepair mod) {
        this.mod = mod;
    }

    @Override
    public String getCommandName() {
        return "armorrepair";
    }

    @Override
    public List<String> getCommandAliases() {
        List<String> aliases = new ArrayList<String>();
        aliases.add("repairarmor"); // convenience alias
        return aliases;
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/armorrepair [status|repair|mode|qol|profile|log|debug|safety|diagnose|on|off|test|reload|restart]";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public boolean canCommandSenderUseCommand(ICommandSender sender) {
        return true; // client command
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) throws CommandException {
        String sub = args.length == 0 ? "status" : args[0].toLowerCase();
        RepairBrain brain = mod.getHandler().getBrain();
        // v4.5.0: every command invocation lands in the debug log file
        DebugLog.log("cmd", "/armorrepair " + joinArgs(args));
        if ("status".equals(sub)) {
            say(sender, EnumChatFormatting.GRAY + "ArmorRepair " + ArmorRepair.VERSION
                    + EnumChatFormatting.WHITE + " state: " + brain.stateName()
                    + (brain.isRuntimeEnabled() ? "" : EnumChatFormatting.RED + " [disabled]"));
            int cd = brain.getCooldownRemaining();
            say(sender, EnumChatFormatting.GRAY + "keybind: " + EnumChatFormatting.WHITE
                    + RepairKeybind.name() + EnumChatFormatting.GRAY + " (Options > Controls >"
                    + " Armor Repair) - one piece per press, "
                    + (ArmorRepairConfig.requireDoublePress
                        ? EnumChatFormatting.GREEN + "double-press safety ON"
                            + EnumChatFormatting.GRAY + " (press " + RepairKeybind.name()
                            + " twice - /armorrepair safety off to disable)"
                        : EnumChatFormatting.YELLOW + "double-press safety OFF"
                            + EnumChatFormatting.GRAY + " (single press triggers)")
                    + (cd > 0 ? EnumChatFormatting.YELLOW + "  [cooling down "
                        + String.format("%.1f", cd / 20.0) + "s]" : "")
                    + EnumChatFormatting.GRAY + "  debug: "
                    + (ArmorRepairConfig.debug ? EnumChatFormatting.GREEN + "on"
                            : EnumChatFormatting.GRAY + "off"));
            String helper;
            if (!ArmorRepairConfig.exeMode()) {
                helper = EnumChatFormatting.GRAY + "input mode: packet (legacy)";
            } else if (HelperBridge.isAlive()) {
                helper = EnumChatFormatting.GREEN + "input mode: exe - helper "
                        + EnumChatFormatting.WHITE + HelperBridge.getVersion()
                        + EnumChatFormatting.GREEN + " running";
            } else if (HelperBridge.isWindows()) {
                helper = EnumChatFormatting.YELLOW + "input mode: exe - helper NOT running "
                        + "(starts with the next repair; /armorrepair restart to try now)";
            } else {
                helper = EnumChatFormatting.YELLOW + "input mode: exe - NOT WINDOWS, packet "
                        + "fallback will be used";
            }
            say(sender, helper);
            say(sender, EnumChatFormatting.GRAY + "config: " + ArmorRepairConfig.summary());
        } else if ("on".equals(sub) || "off".equals(sub)) {
            boolean v = "on".equals(sub);
            brain.setRuntimeEnabled(v);
            say(sender, "ArmorRepair " + (v ? "enabled" : "disabled") + ".");
        } else if ("repair".equals(sub)) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.thePlayer == null) {
                say(sender, EnumChatFormatting.RED + "Not in game - join a server / world first.");
                return;
            }
            String reason = mod.getHandler().triggerRepair(mc, mc.thePlayer, false);
            if (reason == null) {
                say(sender, "Repair flow started: the most damaged armor piece is repaired "
                        + "once. (The keybind does the same.)");
            } else if ("busy".equals(reason)) {
                say(sender, EnumChatFormatting.YELLOW + "A repair flow is already running - "
                        + "press nothing, it finishes on its own.");
            } else if ("cooldown".equals(reason)) {
                say(sender, EnumChatFormatting.YELLOW + "Cooling down - ready in "
                        + String.format("%.1f", brain.getCooldownRemaining() / 20.0) + "s.");
            }
            // every other reason already showed its clean chat line
        } else if ("mode".equals(sub)) {
            if (args.length > 1) {
                String name = args[1].toLowerCase();
                if (!ArmorRepairConfig.setMode(name)) {
                    throw new WrongUsageException("/armorrepair mode [manual|semi|full]");
                }
                mod.getHandler().reloadConfig(); // re-reads the persisted mode
                String what;
                if ("manual".equals(name)) {
                    what = "the key stages and holds the piece, YOU repair it (macro key"
                            + " or chat) and it goes back on automatically";
                } else if ("semi".equals(name)) {
                    what = "the key stages and holds the piece, the mod sends the repair"
                            + " command twice itself and the piece goes back on automatically";
                } else {
                    what = "like semi, and the flow also starts itself when armor falls"
                            + " under " + ArmorRepairConfig.autoRepairBelow + "%";
                }
                say(sender, "Repair mode " + EnumChatFormatting.GREEN + name
                        + EnumChatFormatting.WHITE + ": " + what);
            } else {
                String m = ArmorRepairConfig.mode.toLowerCase();
                say(sender, "Repair mode: " + EnumChatFormatting.GREEN + m
                        + EnumChatFormatting.WHITE + " - switch with /armorrepair mode"
                        + " manual|semi|full");
            }
        } else if ("qol".equals(sub)) {
            if (args.length > 1) {
                boolean on;
                if (args.length > 2 && "on".equalsIgnoreCase(args[2])) {
                    on = true;
                } else if (args.length > 2 && "off".equalsIgnoreCase(args[2])) {
                    on = false;
                } else {
                    throw new WrongUsageException("/armorrepair qol [chat|chests|cinematic] [on|off]");
                }
                if (!net.zaminmc.armorrepair.qol.QolHandler.setGuard(args[1], on)) {
                    throw new WrongUsageException("/armorrepair qol [chat|chests|cinematic] [on|off]");
                }
                say(sender, "QoL guard " + args[1].toLowerCase() + " "
                        + (on ? EnumChatFormatting.GREEN + "on" : EnumChatFormatting.RED + "off"));
            } else {
                say(sender, EnumChatFormatting.GRAY + "qol: "
                        + net.zaminmc.armorrepair.qol.QolHandler.statusLine()
                        + EnumChatFormatting.GRAY + "  toggle with /armorrepair qol"
                        + " chat|chests|cinematic on|off");
            }
        } else if ("profile".equals(sub)) {
            ManualProfile p = mod.getHandler().getProfile();
            if (args.length > 1 && "on".equalsIgnoreCase(args[1])) {
                ArmorRepairConfig.setManualProfile(true);
                mod.getHandler().reloadConfig();
                say(sender, "Manual-mode profiling " + EnumChatFormatting.GREEN + "ON"
                        + EnumChatFormatting.WHITE + " - the next manual repair replays your"
                        + " learned press (" + p.summary() + ").");
            } else if (args.length > 1 && "off".equalsIgnoreCase(args[1])) {
                ArmorRepairConfig.setManualProfile(false);
                mod.getHandler().reloadConfig();
                say(sender, "Manual-mode profiling " + EnumChatFormatting.RED + "OFF"
                        + EnumChatFormatting.WHITE + " - nothing is replayed, but the profile"
                        + " keeps learning from every manual repair.");
            } else if (args.length > 1 && "reset".equalsIgnoreCase(args[1])) {
                p.reset();
                ArmorRepairConfig.saveManualProfile(p);
                say(sender, "Profile reset - everything learned so far is forgotten.");
            } else {
                say(sender, EnumChatFormatting.GRAY + "Manual-mode profiling: "
                        + (ArmorRepairConfig.manualProfile
                            ? EnumChatFormatting.GREEN + "ON (the learned press is replayed)"
                            : EnumChatFormatting.YELLOW + "OFF (learning only - nothing replayed)"));
                say(sender, EnumChatFormatting.GRAY + "profile: " + EnumChatFormatting.WHITE
                        + p.summary());
                say(sender, EnumChatFormatting.GRAY + "last samples: "
                        + EnumChatFormatting.WHITE + lastSamples(p)
                        + EnumChatFormatting.GRAY + "  toggle: /armorrepair profile"
                        + " on|off  clear: /armorrepair profile reset");
            }
        } else if ("log".equals(sub)) {
            say(sender, "Client debug log: " + DebugLog.latestPath());
            say(sender, EnumChatFormatting.GRAY + "history: logs/armorrepair-YYYY-MM-DD-N.log.gz"
                    + " (one archive per game start, Minecraft-style)");
        } else if ("debug".equals(sub)) {
            boolean on;
            if (args.length > 1) {
                String arg = args[1].toLowerCase();
                if (!"on".equals(arg) && !"off".equals(arg)) {
                    throw new WrongUsageException("/armorrepair debug [on|off]");
                }
                on = "on".equals(arg);
            } else {
                on = !ArmorRepairConfig.debug; // plain toggle
            }
            ArmorRepairConfig.setDebug(on);
            say(sender, "Debug mode " + (on
                    ? EnumChatFormatting.GREEN + "enabled" + EnumChatFormatting.WHITE
                        + " - full flow narrative in the console"
                    : EnumChatFormatting.RED + "disabled" + EnumChatFormatting.WHITE
                        + " - console stays clean"));
        } else if ("safety".equals(sub)) {
            boolean on;
            if (args.length > 1) {
                String arg = args[1].toLowerCase();
                if (!"on".equals(arg) && !"off".equals(arg)) {
                    throw new WrongUsageException("/armorrepair safety [on|off]");
                }
                on = "on".equals(arg);
            } else {
                on = !ArmorRepairConfig.requireDoublePress; // plain toggle
            }
            ArmorRepairConfig.setSafety(on);
            say(sender, "Double-press safety " + (on
                    ? EnumChatFormatting.GREEN + "enabled" + EnumChatFormatting.WHITE
                        + " - press " + RepairKeybind.name() + " TWICE (within half a second)"
                        + " to start a repair; a single press does nothing"
                    : EnumChatFormatting.RED + "disabled" + EnumChatFormatting.WHITE
                        + " - a single " + RepairKeybind.name()
                        + " press starts the repair immediately"));
        } else if ("test".equals(sub)) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.thePlayer == null) {
                say(sender, EnumChatFormatting.RED + "TEST not started: join a server / "
                        + "world first.");
                return;
            }
            String err = mod.getHandler().beginTest(mc, mc.thePlayer);
            if ("busy".equals(err)) {
                say(sender, EnumChatFormatting.RED + "TEST not started: a repair flow is "
                        + "already running - wait for it to finish, then run the test again");
            } else if (err != null) {
                say(sender, EnumChatFormatting.RED + "TEST not started: "
                        + RepairBrain.reasonMessage(err));
            } else {
                say(sender, "TEST queued: ONE narrated repair flow on your most-damaged "
                        + "armor piece starts now. Watch chat for the [AR-TEST] verdict.");
            }
        } else if ("diagnose".equals(sub)) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.thePlayer == null) {
                say(sender, EnumChatFormatting.RED + "DIAGNOSE not started: join a server / "
                        + "world first.");
                return;
            }
            String err = mod.getHandler().beginDiagnose(mc, mc.thePlayer);
            if ("no-exe".equals(err)) {
                say(sender, EnumChatFormatting.RED + "DIAGNOSE needs EXE mode on Windows "
                        + "(the real Windows cursor is the thing being checked)");
            } else if ("busy".equals(err)) {
                say(sender, EnumChatFormatting.RED + "DIAGNOSE not started: a repair flow "
                        + "or another diagnose is already running");
            } else {
                say(sender, "DIAGNOSE queued: the inventory opens, the real cursor moves "
                        + "to the helmet slot and every coordinate layer is reported "
                        + "(log prefix [AR-DIAG]). NOTHING is pressed, moved or repaired.");
            }
        } else if ("reload".equals(sub)) {
            mod.getHandler().reloadConfig();
            say(sender, "ArmorRepair config reloaded: " + ArmorRepairConfig.summary());
        } else if ("restart".equals(sub)) {
            HelperBridge.stop();
            String err = HelperBridge.ensureAlive();
            if (err == null) {
                say(sender, EnumChatFormatting.GREEN + "Helper exe restarted (version "
                        + HelperBridge.getVersion() + ").");
            } else {
                say(sender, EnumChatFormatting.RED + "Helper exe failed to start: " + err);
            }
        } else {
            throw new WrongUsageException(getCommandUsage(sender));
        }
    }

    @Override
    public List<String> addTabCompletionOptions(ICommandSender sender, String[] args,
                                                BlockPos pos) {
        if (args.length == 1) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"status", "repair", "mode", "qol", "profile", "log",
                    "debug", "safety", "diagnose", "on", "off", "test", "reload", "restart"}) {
                if (s.startsWith(args[0].toLowerCase())) out.add(s);
            }
            return out;
        }
        String head = args[0].toLowerCase();
        if (args.length == 2 && "mode".equals(head)) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"manual", "semi", "full"}) {
                if (s.startsWith(args[1].toLowerCase())) out.add(s);
            }
            return out;
        }
        if (args.length == 2 && "qol".equals(head)) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"chat", "chests", "cinematic"}) {
                if (s.startsWith(args[1].toLowerCase())) out.add(s);
            }
            return out;
        }
        if (args.length == 3 && "qol".equals(head)) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"on", "off"}) {
                if (s.startsWith(args[2].toLowerCase())) out.add(s);
            }
            return out;
        }
        if (args.length == 2 && ("debug".equals(head) || "safety".equals(head))) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"on", "off"}) {
                if (s.startsWith(args[1].toLowerCase())) out.add(s);
            }
            return out;
        }
        if (args.length == 2 && "profile".equals(head)) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"on", "off", "reset"}) {
                if (s.startsWith(args[1].toLowerCase())) out.add(s);
            }
            return out;
        }
        return null;
    }

    /** Space-joined args for the debug log (empty -> "status"). */
    private static String joinArgs(String[] args) {
        if (args == null || args.length == 0) return "status";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < args.length; i++) {
            sb.append(i == 0 ? "" : " ").append(args[i]);
        }
        return sb.toString();
    }

    /** The last few learned samples for the profile status line. */
    private static String lastSamples(ManualProfile p) {
        if (p.sampleCount() == 0) return "none yet";
        StringBuilder sb = new StringBuilder();
        int n = Math.min(5, p.sampleCount());
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(", ");
            sb.append(String.format("%.1f", p.recentDelay(i) / 20.0))
                    .append("s (").append(p.recentSource(i)).append(")");
        }
        if (p.sampleCount() > n) sb.append(", ...");
        return sb.toString();
    }

    private static void say(ICommandSender sender, String text) {
        sender.addChatMessage(new ChatComponentText(
                EnumChatFormatting.AQUA + "[AR] " + EnumChatFormatting.WHITE + text));
    }
}
