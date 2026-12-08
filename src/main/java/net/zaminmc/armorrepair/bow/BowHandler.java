package net.zaminmc.armorrepair.bow;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.init.Items;
import net.minecraft.item.ItemBow;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.EnumChatFormatting;

import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.client.registry.ClientRegistry;

import net.zaminmc.armorrepair.ArmorRepairConfig;
import net.zaminmc.armorrepair.DebugLog;
import net.zaminmc.armorrepair.RepairKeybind;
import net.zaminmc.armorrepair.helper.BridgeLink;
import net.zaminmc.armorrepair.helper.HelperLink;

import org.lwjgl.input.Keyboard;

/**
 * The Forge adapter for the bow helper engine ({@link BowHelper}) - the
 * same shape as the repair flow's handler/port split.
 *
 * ACTIVATION (the spec's hold-to-activate rule): the helper operates only
 * while the player HOLDS the activation key (default Left Ctrl, rebindable
 * under Options > Controls > Armor Repair) together with a held bow, in
 * game, with no screen open. CTRL is a hold key, never a toggle - the
 * engine's state machine stops and releases everything the moment any
 * condition drops (key released, bow switched away, GUI opened, death,
 * disconnect, world change, arrows gone, bow about to break).
 *
 * THE ACTIVATION KEY AND SPRINT: Left Ctrl is also Minecraft's sprint key,
 * so holding it while switching to a bow is an everyday movement - that is
 * exactly why a burst is always ARMED BY A MANUAL DRAW: the engine never
 * fires from the key alone. The player draws the bow once (that records
 * the duration), and while the key stays held the automated shots follow.
 *
 * INPUT ROUTE (the project's hard rule): the automated draw is a REAL
 * right mouse button press and release through the external helper exe
 * (protocol command MBTN, SendInput) - the vanilla client runs its own
 * use-item lifecycle and sends its own packets, exactly like a physical
 * click. The mod never touches the bow state, the charge or the protocol.
 * The exe refuses the press when the Minecraft window is not the
 * foreground window, and an UP always succeeds so the button can never
 * stay stuck.
 */
public final class BowHandler {

    /** The hold-to-activate keybind (default Left Ctrl, rebindable). */
    public static final KeyBinding ACTIVATION =
            new KeyBinding("key.armorrepair.bowhelper", Keyboard.KEY_LCONTROL,
                    RepairKeybind.CATEGORY);

    private static final BowHelper ENGINE = new BowHelper();
    private static final ProductionPort PORT = new ProductionPort();

    /** Register the keybind (called once from the mod's init phase). */
    public static void register() {
        ClientRegistry.registerKeyBinding(ACTIVATION);
    }

    /** The engine behind /bowhelper status. */
    public static BowHelper engine() {
        return ENGINE;
    }

    /** The production port (for /bowhelper reset). */
    static BowPort port() {
        return PORT;
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        // between worlds every read is false and the engine just cleans up -
        // no state ever crosses a world change
        ENGINE.tick(PORT);
    }

    /**
     * The production {@link BowPort}: live client reads + the helper exe's
     * MBTN for the mouse button. All reads are null-safe (the engine runs
     * its cleanup when the player is gone).
     */
    private static final class ProductionPort implements BowPort {

        @Override
        public boolean enabled() {
            return ArmorRepairConfig.bowHelperEnabled;
        }

        @Override
        public boolean playerActive() {
            Minecraft mc = Minecraft.getMinecraft();
            EntityPlayerSP p = mc.thePlayer;
            return p != null && mc.theWorld != null && !p.isDead;
        }

        @Override
        public boolean screenOpen() {
            return Minecraft.getMinecraft().currentScreen != null;
        }

        @Override
        public boolean holdingBow() {
            ItemStack held = heldStack();
            return held != null && held.getItem() instanceof ItemBow;
        }

        @Override
        public boolean itemInUse() {
            EntityPlayerSP p = Minecraft.getMinecraft().thePlayer;
            return p != null && p.isUsingItem();
        }

        @Override
        public boolean bowKeyHeld() {
            try {
                return ACTIVATION.isKeyDown();
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public boolean arrowsAvailable() {
            EntityPlayerSP p = Minecraft.getMinecraft().thePlayer;
            if (p == null) return false;
            for (ItemStack s : p.inventory.mainInventory) {
                if (s != null && s.getItem() == Items.arrow) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean bowAboutToBreak() {
            ItemStack held = heldStack();
            return held != null && held.getMaxDamage() > 0
                    && held.getItemDamage() >= held.getMaxDamage() - 1;
        }

        @Override
        public void mouseRightDown() throws BowActionException {
            try {
                BridgeLink.INSTANCE.mouseButton(HelperLink.MOUSE_RIGHT, true);
            } catch (HelperLink.Failure e) {
                throw new BowActionException(e.getMessage());
            }
        }

        @Override
        public void mouseRightUp() {
            try {
                BridgeLink.INSTANCE.mouseButton(HelperLink.MOUSE_RIGHT, false);
            } catch (HelperLink.Failure e) {
                // best effort: the exe answers OK for an UP unless it is
                // dead - the log keeps the trace, nothing gets stuck
                note("the right-button release failed: " + e.getMessage());
            }
        }

        @Override
        public void note(String message) {
            DebugLog.log("bow", message);
        }

        @Override
        public void chat(String kind, String message) {
            final String color = "fail".equals(kind)
                    ? EnumChatFormatting.RED.toString()
                    : EnumChatFormatting.GRAY.toString();
            Minecraft mc = Minecraft.getMinecraft();
            Runnable send = new Runnable() {
                public void run() {
                    if (mc.thePlayer != null) {
                        mc.thePlayer.addChatMessage(new ChatComponentText(
                                color + "[AR] " + EnumChatFormatting.WHITE + message));
                    }
                }
            };
            if ("Client thread".equals(Thread.currentThread().getName())) {
                send.run();
            } else {
                mc.addScheduledTask(send);
            }
        }

        @Override
        public void persistBest(long durationMs) {
            ArmorRepairConfig.setBowHelperBest(durationMs);
        }

        @Override
        public long loadBest() {
            return ArmorRepairConfig.bowHelperBestMs;
        }

        @Override
        public String mode() {
            return ArmorRepairConfig.bowHelperMode;
        }

        private static ItemStack heldStack() {
            EntityPlayerSP p = Minecraft.getMinecraft().thePlayer;
            return p == null ? null : p.getHeldItem();
        }
    }
}
