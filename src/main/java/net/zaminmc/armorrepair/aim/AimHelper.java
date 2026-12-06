package net.zaminmc.armorrepair.aim;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.client.registry.ClientRegistry;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent.KeyInputEvent;

import org.lwjgl.input.Keyboard;

import net.zaminmc.armorrepair.ArmorRepairConfig;

/**
 * The AimHelper - the standalone aim-assist feature that ships inside
 * ArmorRepair (v4.4.0, one jar instead of two mods). The aim behaviour is
 * the original one: toggle key G, GUI key H, and while the assist is
 * enabled the closest living target inside the FOV and distance (mobs,
 * players or both) is aimed at with the configured strength - while the
 * attack key is held, or always with requireClick off. Only in-game
 * (v4.4.1): while any screen is open - inventory, a chest, chat - the
 * assist does nothing, like every other keybind.
 *
 * The two additions on top of the original feature:
 *   - the player IGNORE LIST: /aimhelper add|remove <player-name> - players
 *     on the list are never targeted (AimAssistHandler filters them out)
 *   - PERSISTENCE: every setting, the enabled state and the ignore list
 *     live in config/armorrepair.cfg (category "aimhelper") and survive
 *     restarts; the GUI's Apply button saves too
 */
public final class AimHelper {

    public static KeyBinding toggleKey;
    public static KeyBinding guiKey;
    public static boolean aimAssistEnabled = false;
    public static AimAssistConfig config = new AimAssistConfig();

    private AimHelper() {
    }

    /**
     * Registers the keybinds (G toggle, H GUI), the event handlers and the
     * /aimhelper command. Called once from the mod's init phase.
     */
    public static void register() {
        toggleKey = new KeyBinding("Toggle Aim Assist", Keyboard.KEY_G, "MOG-AIMASSIST");
        guiKey = new KeyBinding("Open Aim Assist GUI", Keyboard.KEY_H, "MOG-AIMASSIST");
        ClientRegistry.registerKeyBinding(toggleKey);
        ClientRegistry.registerKeyBinding(guiKey);
        aimAssistEnabled = ArmorRepairConfig.aimAssistEnabled;
        MinecraftForge.EVENT_BUS.register(new AimAssistHandler());
        MinecraftForge.EVENT_BUS.register(new AimHelper());
        net.minecraftforge.client.ClientCommandHandler.instance
                .registerCommand(new AimHelperCommand());
    }

    @SubscribeEvent
    public void onKeyInput(KeyInputEvent event) {
        if (toggleKey.isPressed()) {
            aimAssistEnabled = !aimAssistEnabled;
            ArmorRepairConfig.setAimAssistEnabled(aimAssistEnabled);
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.thePlayer != null) {
                mc.thePlayer.addChatMessage(new ChatComponentText(aimAssistEnabled
                        ? EnumChatFormatting.GREEN + "[MOG-AIMASSIST] Aim Assist ENABLED"
                        : EnumChatFormatting.RED + "[MOG-AIMASSIST] Aim Assist DISABLED"));
            }
        }

        if (guiKey.isPressed()) {
            Minecraft.getMinecraft().displayGuiScreen(new AimAssistGui());
        }
    }
}
