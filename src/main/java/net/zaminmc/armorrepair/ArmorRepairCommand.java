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
 *   debug   v4.0.0: toggle the verbose console logging (debug + debugChat),
 *           persisted to the config; "debug on" / "debug off" set it
 *           explicitly. Default is off - the console stays clean.
 *   safety  v4.1.0: toggle the double-press requirement (default ON: the
 *           repair key must be pressed TWICE within half a second - a
 *           single accidental press does nothing). "safety on" /
 *           "safety off" set it explicitly. Persisted to the config.
 *   reserve v4.3.0 reserveHotbar: reserve ONE hotbar slot (1-9) as the
 *           dedicated staging slot for the armor piece - the flow swaps
 *           the armor with that slot even when it holds an item (vanilla
 *           moves the displaced item to the first free inventory slot).
 *           "reserve 9" / "reserve off". Persisted to the config.
 *           Default off (an EMPTY hotbar slot is required, like v4.0-4.2).
 *   hold    v4.3.0 "Against The Odds": when the repair ITSELF fails (server
 *           refusal, permission denial, timeout), the piece is NOT re-worn -
 *           it stays HELD in the staging hotbar slot with one clean red chat
 *           line, and you repair + re-equip manually. "hold on" / "hold off"
 *           set it explicitly. Persisted to the config. Default ON.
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
        return "/armorrepair [status|repair|debug|safety|reserve|hold|diagnose|on|off|test|reload|restart]";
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
        } else if ("reserve".equals(sub)) {
            if (args.length > 1) {
                String arg = args[1].toLowerCase();
                int slot;
                if ("off".equals(arg) || "none".equals(arg) || "0".equals(arg)) {
                    slot = 0;
                } else {
                    try {
                        slot = Integer.parseInt(arg);
                    } catch (NumberFormatException e) {
                        throw new WrongUsageException("/armorrepair reserve [1-9|off]");
                    }
                    if (slot < 1 || slot > 9) {
                        throw new WrongUsageException("/armorrepair reserve [1-9|off]");
                    }
                }
                ArmorRepairConfig.setReservedSlot(slot);
                if (slot > 0) {
                    say(sender, "Reserved hotbar slot " + EnumChatFormatting.GREEN + slot
                            + EnumChatFormatting.WHITE + " - repairs now swap the armor"
                            + " with that slot even when it holds an item (the item moves"
                            + " to the first free inventory slot and the reserved slot ends"
                            + " empty). /armorrepair reserve off restores the old rule"
                            + " (an empty hotbar slot is required).");
                } else {
                    say(sender, "Reserved slot disabled - repairs need an EMPTY hotbar"
                            + " slot again.");
                }
            } else {
                int cur = ArmorRepairConfig.reserveHotbarSlot;
                say(sender, "Reserved staging slot: "
                        + (cur > 0 ? EnumChatFormatting.GREEN + "hotbar slot " + cur
                                + EnumChatFormatting.WHITE + " (swap works even when the"
                                    + " slot holds an item)"
                                : EnumChatFormatting.GRAY + "off" + EnumChatFormatting.WHITE
                                    + " (an empty hotbar slot is required)")
                        + " - set with /armorrepair reserve [1-9|off]");
            }
        } else if ("hold".equals(sub)) {
            boolean on;
            if (args.length > 1) {
                String arg = args[1].toLowerCase();
                if (!"on".equals(arg) && !"off".equals(arg)) {
                    throw new WrongUsageException("/armorrepair hold [on|off]");
                }
                on = "on".equals(arg);
            } else {
                on = !ArmorRepairConfig.holdOnRepairFailure; // plain toggle
            }
            ArmorRepairConfig.setHoldOnFailure(on);
            say(sender, "Hold on repair failure " + (on
                    ? EnumChatFormatting.GREEN + "enabled" + EnumChatFormatting.WHITE
                        + " - if the repair itself fails, the piece stays HELD in your"
                        + " hand (one red chat line) and you repair + re-equip manually"
                    : EnumChatFormatting.RED + "disabled" + EnumChatFormatting.WHITE
                        + " - a failed repair is rolled back onto your body like before"));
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
            for (String s : new String[]{"status", "repair", "debug", "safety", "reserve",
                    "hold", "diagnose", "on", "off", "test", "reload", "restart"}) {
                if (s.startsWith(args[0].toLowerCase())) out.add(s);
            }
            return out;
        }
        String head = args[0].toLowerCase();
        if (args.length == 2 && ("debug".equals(head) || "safety".equals(head)
                || "hold".equals(head))) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"on", "off"}) {
                if (s.startsWith(args[1].toLowerCase())) out.add(s);
            }
            return out;
        }
        if (args.length == 2 && "reserve".equals(head)) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "off"}) {
                if (s.startsWith(args[1].toLowerCase())) out.add(s);
            }
            return out;
        }
        return null;
    }

    private static void say(ICommandSender sender, String text) {
        sender.addChatMessage(new ChatComponentText(
                EnumChatFormatting.AQUA + "[AR] " + EnumChatFormatting.WHITE + text));
    }
}
