package net.zaminmc.armorrepair;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.zaminmc.armorrepair.helper.HelperBridge;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * ArmorRepair v4.1.0 - client-side armor repair for Forge 1.8.9.
 *
 * v4.0.0: repairs are MANUAL. Press the repair keybind (default Y, rebindable)
 * or run /armorrepair repair and exactly ONE flow runs - on the equipped
 * piece with the LOWEST remaining durability (pieces at 100% are never
 * touched):
 *   1. swap the piece into an EMPTY hotbar slot (a full hotbar is refused
 *      with a clean chat message - no more stash dance),
 *   2. select that hotbar slot,
 *   3. send "/repair hand",
 *   4. wait for the server's confirmation,
 *   5. swap the piece back onto the body,
 *   6. select the splash potion of healing if one is in the hotbar
 *      (otherwise the previously held slot).
 * Spam protection: the keybind drains queued presses and a short cooldown
 * runs after every flow; a hammered key can never trigger a burst.
 * v4.1.0 DOUBLE-PRESS SAFETY (default on, /armorrepair safety): the key
 * must be pressed TWICE within half a second - a single accidental press
 * does nothing but draw one gray hint line.
 *
 * v3.0.0 INPUT ARCHITECTURE (Abaser-style, at the server owner's request):
 * by default (inputMode=exe) NONE of those actions are performed by the mod
 * itself. The mod is ONLY the coordinator: it reads game state and tells the
 * helper WHAT to do, and verifies every step afterwards. The mod owns a
 * small external helper exe (assets/armorrepair/native/ArmorRepairHelper.exe,
 * unpacked to <gameDir>/config/armorrepair/, started with the JVM pid,
 * auto-killed when Minecraft exits by three independent mechanisms) and that
 * helper performs every game-visible input at the OS level - real window
 * messages for the E key, the hotbar digit keys and the chat typing. The
 * VANILLA client then builds and sends every packet itself, transaction
 * ids included. The mod never touches packets in this mode.
 *
 * The legacy mode (inputMode=packet) keeps the v2.x behavior: the mod sends
 * the swaps through PlayerControllerMP.windowClick, C09 held-item changes
 * and sendChatMessage inside a C16/C0D inventory-screen session (guiAssist).
 */
@Mod(modid = ArmorRepair.MODID, name = ArmorRepair.NAME, version = ArmorRepair.VERSION,
     acceptedMinecraftVersions = "[1.8.9]", clientSideOnly = true)
public class ArmorRepair {
    public static final String MODID = "armorrepair";
    public static final String NAME = "ArmorRepair";
    public static final String VERSION = "4.1.0";

    public static final Logger LOGGER = LogManager.getLogger(NAME);

    private static ArmorRepairHandler handler;

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        ArmorRepairConfig.init(event.getModConfigurationDirectory());
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        if (FMLCommonHandler.instance().getSide() == Side.CLIENT) {
            handler = new ArmorRepairHandler();
            MinecraftForge.EVENT_BUS.register(handler);
            net.minecraftforge.client.ClientCommandHandler.instance
                    .registerCommand(new ArmorRepairCommand(this));

            // v4.0.0: the repair keybind (default Y) - one piece per trigger,
            // double-press safety by default (v4.1.0)
            RepairKeybind.register();

            // v4.2.0: the repair MACRO keybind (default TAB) - one real key
            // press sends the configured command exactly like a chat Enter
            // would; the exe flow uses it instead of typing into the chat
            RepairMacro.register();

            // v3.0.0: own the external helper exe for the whole session. It is
            // started in the background (non-blocking) and dies automatically
            // when Minecraft exits (shutdown hook + stdin EOF + pid watch in
            // the exe itself).
            if (HelperBridge.isWindows()) {
                Thread spawner = new Thread(new Runnable() {
                    public void run() {
                        String err = HelperBridge.ensureAlive();
                        if (err != null) {
                            LOGGER.warn("[helper] could not start the ArmorRepairHelper exe: "
                                    + err + " - repair flows will use the packet fallback");
                        }
                    }
                }, "ArmorRepair-HelperStart");
                spawner.setDaemon(true);
                spawner.start();
            } else {
                LOGGER.info("[helper] not Windows - the exe input mode is unavailable, "
                        + "packet fallback will be used");
            }

            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                public void run() {
                    HelperBridge.stop();
                }
            }, "ArmorRepair-Shutdown"));

            LOGGER.info("ArmorRepair " + VERSION + " loaded (client-side only, input mode: "
                    + ArmorRepairConfig.inputMode + ", repair key: " + RepairKeybind.name()
                    + "). " + ArmorRepairConfig.summary());
        }
    }

    public ArmorRepairHandler getHandler() {
        return handler;
    }
}
