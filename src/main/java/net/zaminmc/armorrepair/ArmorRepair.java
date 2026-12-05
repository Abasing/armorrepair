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
 * ArmorRepair v4.3.1 - client-side armor repair for Forge 1.8.9.
 *
 * Press the repair keybind (default Y, rebindable) or run /armorrepair
 * repair and exactly ONE flow runs - on the equipped piece with the LOWEST
 * remaining durability (pieces at 100% are never touched):
 *   1. swap the piece into the configured repair slot (default hotbar
 *      slot 3); when that slot holds an item, the item first moves to the
 *      last empty hotbar slot (announced in chat) and returns after the
 *      re-equip - and when NO empty hotbar slot exists, the piece is
 *      swapped DIRECTLY with the occupier through the same number-key swap
 *      (v4.3.1: no empty-slot requirement - vanilla relocates the occupier
 *      to the first free inventory slot and the outcome line names where
 *      it went),
 *   2. select that hotbar slot so the piece is HELD in your hand,
 *   3. WATCH the piece's synced durability: the repair is YOUR macro key
 *      press (default TAB, the exact chat-Enter packet) - the flow itself
 *      never sends a command (the 4.2.1 ghost-item failure: the mod-sent
 *      command never repaired the mod-held piece). The moment the damage
 *      drops, the piece is swapped back onto your body and the held item
 *      is restored. When the watch times out the piece is re-equipped
 *      UNREPAIRED with a clear warning (wearBackOnTimeout) - you never
 *      fight without armor because a repair did not happen.
 * With autoRepairBelow (default 30%) the flow also starts itself when the
 * most damaged worn piece falls under that percent, with a chat hint
 * BEFORE anything is swapped, and backs off after a run without a confirmed
 * repair. When you are calm, the mod drops the empty bottles drunk potions
 * leave in the hotbar - potions are never touched.
 * Spam protection: the keybind drains queued presses, a short cooldown runs
 * after every flow, and the double-press safety (v4.1.0) is on by default.
 *
 * v4.2.0 MACRO KEY: the repair command itself goes out on ONE real key
 * press of the repair-macro keybind (default TAB, rebindable) - a press
 * (the player's own) sends the configured command through the exact
 * chat-Enter code path (Forge's GuiScreen.sendChatMessage mirror,
 * C01PacketChatMessage). No chat screen is opened, nothing is typed.
 *
 * v3.0.0 INPUT ARCHITECTURE (Abaser-style, at the server owner's request):
 * by default (inputMode=exe) the swaps and the cursor are performed by the
 * mod's small external helper exe (assets/armorrepair/native/
 * ArmorRepairHelper.exe, unpacked to <gameDir>/config/armorrepair/, started
 * with the JVM pid, auto-killed when Minecraft exits by three independent
 * mechanisms) - real window messages for the E key and the hotbar digit
 * keys, a real SendInput move for the hover. The macro key press is the
 * same kind of real OS-level input; only the command SEND is mod-side
 * (the chat-Enter mirror), because that is the feature: the key press
 * means "send the repair command now".
 *
 * The legacy mode (inputMode=packet) keeps the v2.x behavior: the mod sends
 * the swaps through PlayerControllerMP.windowClick and C09 held-item changes inside a C16/C0D session (guiAssist).
 */
@Mod(modid = ArmorRepair.MODID, name = ArmorRepair.NAME, version = ArmorRepair.VERSION,
     acceptedMinecraftVersions = "[1.8.9]", clientSideOnly = true)
public class ArmorRepair {
    public static final String MODID = "armorrepair";
    public static final String NAME = "ArmorRepair";
    public static final String VERSION = "4.3.1";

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
            // would; v4.2.2: the player's own manual repair key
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
                    + ", macro key: " + RepairMacro.name()
                    + "). " + ArmorRepairConfig.summary());
        }
    }

    public ArmorRepairHandler getHandler() {
        return handler;
    }
}
