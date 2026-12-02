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
 * ArmorRepair v3.0.0 - client-side automatic armor repair for Forge 1.8.9.
 *
 * When an equipped armor piece drops below the configured durability
 * threshold, the mod repairs it like a player would:
 *   1. swap the piece into an EMPTY hotbar slot,
 *   2. select that hotbar slot,
 *   3. send "/repair hand",
 *   4. wait for the server's confirmation,
 *   5. swap the piece back onto the body,
 *   6. select the splash potion of healing if one is in the hotbar
 *      (otherwise the previously held slot).
 *
 * v3.0.0 INPUT ARCHITECTURE (Abaser-style, at the server owner's request):
 * by default (inputMode=exe) NONE of those actions are performed by the mod
 * itself. The mod owns a small external helper exe
 * (assets/armorrepair/native/ArmorRepairHelper.exe, unpacked to a temp dir,
 * started with the JVM pid, auto-killed when Minecraft exits by three
 * independent mechanisms) and that helper performs every game-visible input
 * by posting real window messages into the Minecraft window - the E key,
 * the hotbar digit keys, the chat typing. The VANILLA client then builds
 * and sends every packet itself, transaction ids included. The mod only
 * reads state (screens, inventory, hovered slot) to verify each step.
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
    public static final String VERSION = "3.0.0";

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
                    + ArmorRepairConfig.inputMode + "). " + ArmorRepairConfig.summary());
        }
    }

    public ArmorRepairHandler getHandler() {
        return handler;
    }
}
