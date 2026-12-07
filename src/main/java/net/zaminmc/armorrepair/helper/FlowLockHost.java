package net.zaminmc.armorrepair.helper;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.zaminmc.armorrepair.ArmorRepair;

/**
 * The Minecraft-facing half of the v4.4.0 flow input lock (the pure state
 * machine lives in {@link FlowInputLock} - split so the headless test JVM,
 * which has no Minecraft classes, can link and verify the state machine).
 *
 * The host does three things while the lock is active:
 *
 *   tick(mc)        - called every client tick by the handler: logs the
 *                     transitions, checks the 15 s valve, force-unpresses
 *                     all keys (layer 3) and takes over a vanilla inventory
 *                     screen the player opened themselves (layer 1
 *                     backstop - only when their cursor is empty, because a
 *                     screen swap with an item on the cursor would misplace
 *                     it).
 *
 *   onGuiOpen(event)- layer 1: while the lock holds, inventory screens
 *                     become {@link GuardedScreens.LockedInventory} twins
 *                     (all keys dead, all clicks dead, ONLY Esc bails) and
 *                     GuiChat opens are canceled (no chat mid-grab).
 *
 * The valve: when the lock somehow runs longer than FlowInputLock.VALVE_MS,
 * every guard releases itself - playing freely beats a stuck flow, and the
 * flow keeps verifying its own clicks regardless.
 */
public final class FlowLockHost {

    private static boolean lastLoggedActive;

    private FlowLockHost() {
    }

    /**
     * Per-tick maintenance (called by the handler every client tick; it
     * short-circuits to the transition bookkeeping while inactive).
     */
    public static void tick(Minecraft mc) {
        boolean active = FlowInputLock.isActive();
        if (active != lastLoggedActive) {
            lastLoggedActive = active;
            if (active) {
                ArmorRepair.LOGGER.info("[lock] flow click phase - player keyboard"
                        + " and mouse locked (Esc still bails; the watch phase plays"
                        + " free)");
            } else {
                ArmorRepair.LOGGER.info("[lock] released"
                        + (FlowInputLock.isValveReleased()
                            ? " (the safety valve had already let you play)"
                            : " - the click phase ended"));
            }
        }
        if (!active) return;
        FlowInputLock.checkValve();
        if (FlowInputLock.isValveReleased()) {
            // logged once, on the tick the valve trips
            if (!valveLogged) {
                valveLogged = true;
                ArmorRepair.LOGGER.warn("[lock] the click phase ran longer than "
                        + (FlowInputLock.VALVE_MS / 1000) + "s - the input lock released"
                        + " itself so you are never frozen; the flow keeps running and"
                        + " verifies its own clicks");
            }
            return;
        }
        // layer 3: every POLLED key consumer loses the race against this
        // (movement input and the Q drop are read in the NEXT tick's world
        // tick, which runs before the input loops)
        KeyBinding.unPressAllKeys();
        // layer 1 backstop: a vanilla inventory screen the player opened
        // themselves (allowed during the watch) becomes locked the moment a
        // click phase begins. Only when their cursor is empty - swapping the
        // screen object with an item on the cursor would misplace it.
        if (mc == null || mc.thePlayer == null) return;
        GuiScreen screen = mc.currentScreen;
        if (screen instanceof GuiInventory
                && !(screen instanceof GuardedScreens.ArmorRepairScreen)) {
            EntityPlayerSP player = mc.thePlayer;
            if (player.inventory.getItemStack() == null) {
                mc.displayGuiScreen(new GuardedScreens.LockedInventory(player));
                ArmorRepair.LOGGER.info("[lock] your open inventory screen is locked"
                        + " for the swap (Esc bails out)");
            }
        }
    }

    private static boolean valveLogged;

    /**
     * Layer 1 decision for {@code GuiOpenEvent} while the lock is active:
     * inventory screens become locked twins, chat is canceled. The handler
     * calls this FIRST, before its exe-mode guard and the QOL chat guard.
     *
     * @return true when the event was consumed (the caller returns)
     */
    public static boolean onGuiOpen(GuiOpenEvent event) {
        if (!FlowInputLock.isActive() || FlowInputLock.isValveReleased()) return false;
        GuiScreen gui = event.gui;
        if (gui instanceof GuiChat) {
            event.setCanceled(true);
            return true; // no chat mid-grab
        }
        if (gui instanceof GuiInventory
                && !(gui instanceof GuardedScreens.ArmorRepairScreen)) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.thePlayer != null) {
                event.gui = new GuardedScreens.LockedInventory(mc.thePlayer);
            }
            return true;
        }
        return false;
    }
}
