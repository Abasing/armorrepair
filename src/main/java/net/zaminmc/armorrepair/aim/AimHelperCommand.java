package net.zaminmc.armorrepair.aim;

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

import net.zaminmc.armorrepair.ArmorRepairConfig;
import net.zaminmc.armorrepair.DebugLog;

/**
 * /aimhelper [status|add|remove|list|on|off] - the client-side control
 * command for the AimHelper feature (v4.4.0).
 *
 *   add <player-name>    the assist never targets this player
 *   remove <player-name> take the player off the ignore list
 *   list                 show the ignore list
 *   on / off             enable or disable the assist (persisted)
 *   status (default)     enabled state, targeting summary, ignore list
 *
 * Every change is saved to config/armorrepair.cfg immediately.
 */
public class AimHelperCommand extends CommandBase {

    @Override
    public String getCommandName() {
        return "aimhelper";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/aimhelper [status|add|remove <player-name>|list|on|off]";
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
        if ("add".equals(sub) || "remove".equals(sub)) {
            if (args.length < 2 || args[1].trim().isEmpty()) {
                throw new WrongUsageException("/aimhelper " + sub + " <player-name>");
            }
            String name = args[1].trim();
            boolean changed = "add".equals(sub)
                    ? AimHelper.config.addIgnored(name)
                    : AimHelper.config.removeIgnored(name);
            // v4.5.0: ignore-list changes land in the debug log file
            DebugLog.log("aim", "/aimhelper " + sub + " " + name
                    + (changed ? " - applied and saved" : " - no change"));
            if (changed) {
                AimHelper.config.save(ArmorRepairConfig.getConfigFile());
                say(sender, EnumChatFormatting.GREEN + ("add".equals(sub)
                        ? name + " is now ignored - the assist will never target them"
                        : name + " removed from the ignore list"));
            } else if ("add".equals(sub)) {
                say(sender, EnumChatFormatting.YELLOW + name
                        + " is already on the ignore list");
            } else {
                say(sender, EnumChatFormatting.YELLOW + name
                        + " is not on the ignore list");
            }
            return;
        }
        if ("list".equals(sub)) {
            List<String> ignored = AimHelper.config.ignoredPlayers;
            if (ignored.isEmpty()) {
                say(sender, "The ignore list is empty - every player can be targeted."
                        + EnumChatFormatting.GRAY + " Add with /aimhelper add <name>");
            } else {
                say(sender, EnumChatFormatting.WHITE + "Ignored players ("
                        + ignored.size() + "): " + EnumChatFormatting.GRAY
                        + joinNames(ignored));
            }
            return;
        }
        if ("on".equals(sub) || "off".equals(sub)) {
            boolean on = "on".equals(sub);
            AimHelper.aimAssistEnabled = on;
            ArmorRepairConfig.setAimAssistEnabled(on);
            DebugLog.log("aim", "aim assist -> " + (on ? "ENABLED" : "DISABLED")
                    + " (persisted)");
            say(sender, "Aim Assist " + (on
                    ? EnumChatFormatting.GREEN + "ENABLED" + EnumChatFormatting.WHITE
                        + " - toggle in game with G"
                    : EnumChatFormatting.RED + "DISABLED" + EnumChatFormatting.WHITE
                        + " - toggle in game with G"));
            return;
        }
        if ("status".equals(sub)) {
            say(sender, "AimHelper (in ArmorRepair " + net.zaminmc.armorrepair.ArmorRepair.VERSION
                    + "): " + (AimHelper.aimAssistEnabled
                        ? EnumChatFormatting.GREEN + "ENABLED"
                        : EnumChatFormatting.RED + "DISABLED")
                    + EnumChatFormatting.GRAY + "  toggle G, GUI H");
            say(sender, EnumChatFormatting.GRAY + "range " + AimHelper.config.maxDistance
                    + " blocks, FOV " + AimHelper.config.fov + ", mobs "
                    + (AimHelper.config.onlyMobs ? "on" : "off") + ", players "
                    + (AimHelper.config.onlyPlayers ? "on" : "off")
                    + (AimHelper.config.requireClick ? ", only while attacking" : ""));
            int n = AimHelper.config.ignoredPlayers.size();
            say(sender, EnumChatFormatting.GRAY + "ignore list (" + n + "): "
                    + (n == 0 ? "empty" : joinNames(AimHelper.config.ignoredPlayers)));
            return;
        }
        throw new WrongUsageException(getCommandUsage(sender));
    }

    @Override
    public List<String> addTabCompletionOptions(ICommandSender sender, String[] args,
                                                BlockPos pos) {
        if (args.length == 1) {
            List<String> out = new ArrayList<String>();
            for (String s : new String[]{"status", "add", "remove", "list", "on", "off"}) {
                if (s.startsWith(args[0].toLowerCase())) out.add(s);
            }
            return out;
        }
        String head = args[0].toLowerCase();
        if (args.length == 2 && ("remove".equals(head) || "add".equals(head))
                && !AimHelper.config.ignoredPlayers.isEmpty()) {
            List<String> out = new ArrayList<String>();
            for (String n : AimHelper.config.ignoredPlayers) {
                if (n.toLowerCase().startsWith(args[1].toLowerCase())) out.add(n);
            }
            return out;
        }
        return null;
    }

    private static String joinNames(List<String> names) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(names.get(i));
        }
        return sb.toString();
    }

    private static void say(ICommandSender sender, String text) {
        sender.addChatMessage(new ChatComponentText(
                EnumChatFormatting.AQUA + "[AR] " + EnumChatFormatting.WHITE + text));
    }
}
