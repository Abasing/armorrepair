package net.zaminmc.armorrepair.qol;

import net.minecraft.block.Block;
import net.minecraft.block.BlockChest;
import net.minecraft.block.BlockEnderChest;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiChat;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.event.entity.player.PlayerInteractEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.zaminmc.armorrepair.ArmorRepair;
import net.zaminmc.armorrepair.ArmorRepairConfig;
import net.zaminmc.armorrepair.DebugLog;

/**
 * v4.4.0 INPUT QoL - three small guards around the vanilla input paths, all
 * enabled by default and switchable in config/armorrepair.cfg (category
 * "qol") and at runtime with /armorrepair qol:
 *
 *   doubleTapChat   chat (the T key) opens on the SECOND press within a
 *                   short window - a single accidental T press mid-fight
 *                   opens nothing. The slash key, command links and every
 *                   other chat-open source are untouched: only the opens
 *                   that arrive while the chat key is held are gated
 *                   (vanilla fires the open from the same key press, so
 *                   the key state is the exact discriminator).
 *
 *   doubleTapChests chests, trapped chests and ender chests open on the
 *                   SECOND right-click within the window - an accidental
 *                   right-click while PvPing can never expose the chest
 *                   inventory. Sneak-clicks (placing blocks against a
 *                   chest) keep working on the first click, and holding
 *                   the button never sneaks an open through (only fresh
 *                   presses count).
 *
 *   blockCinematic  the cinematic (smooth) camera is forced back off the
 *                   moment anything turns it on - the F8-style toggle and
 *                   other mods included. Turn the config off when you
 *                   actually want the cinematic camera.
 *
 * All three read vanilla state and cancel vanilla events - no packets of
 * their own, nothing the server can see.
 */
public final class QolHandler {

    /** The double-tap window for chat and chests (the repair double-press uses 500 ms). */
    public static final long DOUBLE_TAP_MS = 350;

    /** Timestamp of the swallowed first chat-open (0 = none pending). */
    private static long firstChatTapMs;
    /** Timestamp of the swallowed first chest right-click (0 = none pending). */
    private static long firstChestTapMs;
    /** End-of-previous-tick state of the use-item key (fresh-press detection). */
    private static boolean useKeyWasDown;
    /** The one-per-session console note when a cinematic turn-on is forced off. */
    private static boolean cinematicNoteLogged;
    /** v4.5.0: rate limit for the cinematic forced-off debug lines. */
    private static long lastCinematicKillMs;

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.START) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (ArmorRepairConfig.blockCinematic && mc.gameSettings.smoothCamera) {
            mc.gameSettings.smoothCamera = false;
            if (!cinematicNoteLogged) {
                cinematicNoteLogged = true;
                ArmorRepair.LOGGER.info("[qol] the cinematic camera was switched on -"
                        + " forced back off (blockCinematic=true; set it false in"
                        + " config/armorrepair.cfg to use cinematic mode)");
            }
            // v4.5.0: every forced-off lands in the debug file (rate-limited
            // to once per 5 s - another mod fighting back would spam)
            long now = System.currentTimeMillis();
            if (now - lastCinematicKillMs > 5000) {
                lastCinematicKillMs = now;
                DebugLog.log("qol", "cinematic camera forced OFF (something turned it on)"
                        + " - this is the 'cinematic turned on during PvP' protection");
            }
        }
        useKeyWasDown = mc.gameSettings != null
                && mc.gameSettings.keyBindUseItem.isKeyDown();
    }

    /**
     * The chat gate: vanilla opens GuiChat from the T press itself, so the
     * open event IS the press. Only opens that arrive with the chat key
     * held are ours to gate; the first one is cancelled and must be
     * confirmed with a second press inside the window.
     */
    @SubscribeEvent
    public void onGuiOpen(GuiOpenEvent event) {
        if (!ArmorRepairConfig.doubleTapChat) return;
        if (event.gui == null || !(event.gui instanceof GuiChat)) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.thePlayer == null || mc.theWorld == null) return;
        // the slash key, clickable command links and mod sources open the
        // same screen WITHOUT the chat key held - they pass through
        if (!mc.gameSettings.keyBindChat.isKeyDown()) return;
        long now = System.currentTimeMillis();
        if (firstChatTapMs > 0 && now - firstChatTapMs <= DOUBLE_TAP_MS) {
            firstChatTapMs = 0; // the second tap - the chat opens
            DebugLog.log("qol", "chat opened on the SECOND T press (the gate worked)");
            if (ArmorRepairConfig.debug) {
                ArmorRepair.LOGGER.info("[qol] chat opened on the second T press");
            }
            return;
        }
        firstChatTapMs = now;
        event.setCanceled(true);
        DebugLog.log("qol", "first T press swallowed - the chat opens on the second "
                + "press within " + DOUBLE_TAP_MS + " ms (doubleTapChat)");
        if (ArmorRepairConfig.debug) {
            ArmorRepair.LOGGER.info("[qol] the first T press was swallowed - press it"
                    + " again within " + DOUBLE_TAP_MS + " ms to open the chat");
        }
    }

    /**
     * The chest gate: the first non-sneaking right-click on a chest,
     * trapped chest or ender chest is cancelled; a second fresh press
     * inside the window opens it. Held-button repeats are always cancelled
     * so a long press can never count as the second click. (Forge 1.8.9
     * fires ONE PlayerInteractEvent with an action enum - only the
     * RIGHT_CLICK_BLOCK actions are ours.)
     */
    @SubscribeEvent
    public void onInteract(PlayerInteractEvent event) {
        if (event.action != PlayerInteractEvent.Action.RIGHT_CLICK_BLOCK) return;
        if (!ArmorRepairConfig.doubleTapChests) return;
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null || mc.thePlayer == null) return;
        Block block = event.world.getBlockState(event.pos).getBlock();
        if (!(block instanceof BlockChest) && !(block instanceof BlockEnderChest)) return;
        if (event.entityPlayer.isSneaking()) return; // placing against it - untouched

        boolean freshPress = mc.gameSettings.keyBindUseItem.isKeyDown() && !useKeyWasDown;
        if (!freshPress) {
            // a held-button auto-repeat (or an event without a fresh press):
            // never counts as a click and never opens the chest
            event.setCanceled(true);
            return;
        }
        long now = System.currentTimeMillis();
        if (firstChestTapMs > 0 && now - firstChestTapMs <= DOUBLE_TAP_MS) {
            firstChestTapMs = 0; // the second press - the chest opens
            DebugLog.log("qol", "chest opened on the SECOND right-click (the gate worked)");
            if (ArmorRepairConfig.debug) {
                ArmorRepair.LOGGER.info("[qol] chest opened on the second right-click");
            }
            return;
        }
        firstChestTapMs = now;
        event.setCanceled(true);
        DebugLog.log("qol", "first chest right-click swallowed - click again within "
                + DOUBLE_TAP_MS + " ms to open it (doubleTapChests, "
                + block.getClass().getSimpleName() + " at " + event.pos + ")");
        if (ArmorRepairConfig.debug) {
            ArmorRepair.LOGGER.info("[qol] the first chest right-click was swallowed -"
                    + " click again within " + DOUBLE_TAP_MS + " ms to open it");
        }
    }

    /** One gray status line for /armorrepair qol. */
    public static String statusLine() {
        return "chat double-tap " + onOff(ArmorRepairConfig.doubleTapChat)
                + ", chest double-click " + onOff(ArmorRepairConfig.doubleTapChests)
                + ", cinematic block " + onOff(ArmorRepairConfig.blockCinematic);
    }

    private static String onOff(boolean v) {
        return v ? "on" : "off";
    }

    /** /armorrepair qol chat|chests|cinematic on|off - returns false on a bad name. */
    public static boolean setGuard(String name, boolean on) {
        String n = name == null ? "" : name.toLowerCase();
        if ("chat".equals(n)) ArmorRepairConfig.doubleTapChat = on;
        else if ("chests".equals(n)) ArmorRepairConfig.doubleTapChests = on;
        else if ("cinematic".equals(n)) ArmorRepairConfig.blockCinematic = on;
        else return false;
        DebugLog.log("qol", "guard " + n + " -> " + (on ? "on" : "off"));
        if (ArmorRepairConfig.getConfigFile() != null) {
            ArmorRepairConfig.getConfigFile()
                    .get("qol", n, true, "input QoL guard").set(on);
            ArmorRepairConfig.getConfigFile().save();
        }
        return true;
    }

    public QolHandler() {
    }
}
