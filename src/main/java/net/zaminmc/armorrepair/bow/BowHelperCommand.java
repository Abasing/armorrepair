package net.zaminmc.armorrepair.bow;

import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.CommandException;
import net.minecraft.command.ICommandSender;
import net.minecraft.command.WrongUsageException;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;

import net.zaminmc.armorrepair.ArmorRepairConfig;
import net.zaminmc.armorrepair.DebugLog;

/**
 * /bowhelper [status|on|off|mode fresh|best|reset] - the client-side control
 * command for the bow helper (v4.6.0).
 *
 *   on / off              enable or disable the helper (persisted)
 *   mode fresh|best       the repeat source: the latest recording or the
 *                         stored duration (persisted)
 *   reset                 forget every recording (and the stored best)
 *   status (default)      enabled state, mode, recorded/stored durations,
 *                         the manual rhythm gap and the session counters
 *
 * Every change is saved to config/armorrepair.cfg immediately. The
 * activation key itself is the rebindable "Bow Helper" keybind (default
 * Left Ctrl) under Options > Controls > Armor Repair.
 */
public class BowHelperCommand extends CommandBase {

    @Override
    public String getCommandName() {
        return "bowhelper";
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/bowhelper [status|on|off|mode fresh|best|reset]";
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
        if ("on".equals(sub) || "off".equals(sub)) {
            boolean on = "on".equals(sub);
            ArmorRepairConfig.setBowHelperEnabled(on);
            DebugLog.log("bow", "/bowhelper " + sub + " -> "
                    + (on ? "ENABLED" : "DISABLED") + " (persisted)");
            say(sender, "Bow Helper " + (on
                    ? EnumChatFormatting.GREEN + "ENABLED" + EnumChatFormatting.WHITE
                    : EnumChatFormatting.RED + "DISABLED" + EnumChatFormatting.WHITE)
                    + " - draw the bow once, then hold the activation key ("
                    + EnumChatFormatting.GRAY + keyName() + EnumChatFormatting.WHITE
                    + ") to repeat the recorded draw");
            return;
        }
        if ("mode".equals(sub)) {
            if (args.length < 2) {
                throw new WrongUsageException("/bowhelper mode fresh|best");
            }
            if (ArmorRepairConfig.setBowHelperMode(args[1])) {
                DebugLog.log("bow", "/bowhelper mode " + args[1] + " (persisted)");
                say(sender, "Bow Helper mode -> "
                        + EnumChatFormatting.AQUA + args[1].toLowerCase()
                        + EnumChatFormatting.WHITE + " ("
                        + ("best".equalsIgnoreCase(args[1])
                            ? "repeats the stored duration"
                            : "repeats the latest recording") + ")");
            } else {
                throw new WrongUsageException("/bowhelper mode fresh|best");
            }
            return;
        }
        if ("reset".equals(sub)) {
            BowHandler.engine().resetRecordings(BowHandler.port());
            DebugLog.log("bow", "/bowhelper reset - every recording cleared");
            say(sender, "Bow Helper recordings cleared (the stored best too)");
            return;
        }
        if ("status".equals(sub)) {
            BowHelper engine = BowHandler.engine();
            say(sender, EnumChatFormatting.WHITE + "Bow Helper: "
                    + (ArmorRepairConfig.bowHelperEnabled
                        ? EnumChatFormatting.GREEN + "enabled" : EnumChatFormatting.RED + "disabled")
                    + EnumChatFormatting.WHITE + ", mode "
                    + EnumChatFormatting.AQUA + ArmorRepairConfig.bowHelperMode
                    + EnumChatFormatting.WHITE + ", activation key "
                    + EnumChatFormatting.GRAY + keyName());
            say(sender, "  latest draw: " + fmt(engine.getLatestDrawMs())
                    + " | stored best: " + fmt(engine.getBestDrawMs())
                    + " | rhythm gap: " + fmt(engine.getLastGapMs()));
            say(sender, "  session: " + engine.getRecordedCount() + " recording(s), "
                    + engine.getFiredCount() + " automated shot(s), state: "
                    + engine.stateName());
            return;
        }
        throw new WrongUsageException(getCommandUsage(sender));
    }

    private static String fmt(long ms) {
        return ms < 0 ? "none" : ms + " ms";
    }

    private static String keyName() {
        try {
            return org.lwjgl.input.Keyboard.getKeyName(BowHandler.ACTIVATION.getKeyCode());
        } catch (Throwable t) {
            return "?";
        }
    }

    private static void say(ICommandSender sender, String message) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer != null) {
            mc.thePlayer.addChatMessage(new ChatComponentText(
                    EnumChatFormatting.GRAY + "[AR] " + EnumChatFormatting.WHITE + message));
        }
    }
}
