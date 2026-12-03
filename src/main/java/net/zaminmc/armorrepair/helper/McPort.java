package net.zaminmc.armorrepair.helper;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiTextField;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPotion;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;

import net.zaminmc.armorrepair.RepairBrain;
import net.zaminmc.armorrepair.RepairMacro;
import net.minecraftforge.fml.relauncher.ReflectionHelper;

/**
 * The production {@link GamePort}: every read the flow needs, taken from the
 * LIVE Minecraft client. Reads that must run on the client thread hop there
 * (the flow runs on the ArmorRepair-Native executor).
 *
 * Reflection notes (ForgeGradle 2.1 reobfuscation): direct field/method
 * references are reobfuscated automatically and are used wherever possible
 * (gameSettings keybinds, container slots, inventory arrays). The two
 * private vanilla members the flow must read - {@code GuiContainer.theSlot}
 * and {@code GuiChat.inputField} - can only be reached reflectively, so BOTH
 * names are passed (SRG for production, MCP for the dev workspace).
 */
public final class McPort implements GamePort {

    /** Singleton - the port is stateless. */
    public static final McPort INSTANCE = new McPort();

    /** GuiContainer.theSlot - SRG name first, then MCP name. */
    private static Field theSlotField;
    private static boolean theSlotTried;

    /** GuiChat.inputField - SRG name first, then MCP name. */
    private static Field chatFieldField;
    private static boolean chatFieldTried;

    private McPort() {
    }

    // ------------------------------------------------------------ lifecycle

    @Override
    public boolean playerActive() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc.thePlayer != null && mc.theWorld != null && !mc.thePlayer.isDead;
    }

    @Override
    public int screenKind() {
        GuiScreen s = Minecraft.getMinecraft().currentScreen;
        if (s == null) return SCREEN_NONE;
        if (s instanceof GuiInventory) return SCREEN_INVENTORY; // guarded twin included
        if (s instanceof GuiChat) return SCREEN_CHAT;           // guarded twin included
        return SCREEN_OTHER;
    }

    @Override
    public String screenName() {
        GuiScreen s = Minecraft.getMinecraft().currentScreen;
        return s == null ? "none" : s.getClass().getSimpleName();
    }

    // ------------------------------------------------------------- reads

    @Override
    public int heldSlot() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc.thePlayer != null ? mc.thePlayer.inventory.currentItem : -1;
    }

    @Override
    public RepairBrain.ItemView hotbarView(final int hotbarIndex) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer == null) return empty();
        return view(mc.thePlayer.inventory.mainInventory[hotbarIndex]);
    }

    @Override
    public RepairBrain.ItemView armorView(final int armorIndex) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer == null) return empty();
        // read through the container so the data source is exactly the slot
        // the digit key swaps: container slot 5+armorIndex (5=helmet..8=boots,
        // NativeFlow's 0=helmet..3=boots convention)
        return view(mc.thePlayer.inventoryContainer.getSlot(5 + armorIndex).getStack());
    }

    @Override
    public int hoveredContainerSlot() {
        GuiScreen s = Minecraft.getMinecraft().currentScreen;
        if (!(s instanceof GuiContainer)) return -1;
        Field f = theSlot();
        if (f == null) return -1;
        try {
            Object hovered = f.get(s);
            return hovered instanceof net.minecraft.inventory.Slot
                    ? ((net.minecraft.inventory.Slot) hovered).slotNumber : -1;
        } catch (IllegalAccessException e) {
            return -1;
        }
    }

    @Override
    public int[] slotGuiPoint(final int containerSlot) {
        return onClientThread(new Callable<int[]>() {
            public int[] call() {
                Minecraft mc = Minecraft.getMinecraft();
                GuiScreen s = mc.currentScreen;
                if (!(s instanceof GuiContainer)) return null;
                net.minecraft.inventory.Slot slot =
                        ((GuiContainer) s).inventorySlots.getSlot(containerSlot);
                int guiLeft = (s.width - 176) / 2;  // GuiContainer.initGui arithmetic
                int guiTop = (s.height - 166) / 2;  // for the 176x166 GuiInventory
                return new int[]{
                        guiLeft + slot.xDisplayPosition + 8,   // slot center (16x16 art)
                        guiTop + slot.yDisplayPosition + 8,
                        s.width, s.height};
            }
        }, null);
    }

    @Override
    public String chatFieldText() {
        GuiScreen s = Minecraft.getMinecraft().currentScreen;
        if (s instanceof GuardedScreens.GuardedChat) {
            return ((GuardedScreens.GuardedChat) s).inputText();
        }
        if (s instanceof GuiChat) {
            Field f = vanillaChatField();
            if (f != null) {
                try {
                    Object tf = f.get(s);
                    return tf instanceof GuiTextField ? ((GuiTextField) tf).getText() : null;
                } catch (IllegalAccessException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    @Override
    public int hotbarKeyVk(int slot) {
        try {
            return WinKeys.map(Minecraft.getMinecraft().gameSettings.keyBindsHotbar[slot]
                    .getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public int hotbarKeyLwjgl(int slot) {
        try {
            int code = Minecraft.getMinecraft().gameSettings.keyBindsHotbar[slot].getKeyCode();
            return code > 0 ? code : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public int inventoryKeyVk() {
        try {
            return WinKeys.map(Minecraft.getMinecraft().gameSettings.keyBindInventory.getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public int inventoryKeyLwjgl() {
        try {
            int code = Minecraft.getMinecraft().gameSettings.keyBindInventory.getKeyCode();
            return code > 0 ? code : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public int chatKeyVk() {
        try {
            return WinKeys.map(Minecraft.getMinecraft().gameSettings.keyBindChat.getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public int macroKeyVk() {
        try {
            return WinKeys.map(RepairMacro.MACRO.getKeyCode());
        } catch (Throwable t) {
            return -1;
        }
    }

    @Override
    public int healPotionHotbarSlot() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.thePlayer == null) return -1;
        for (int i = 0; i < 9; i++) {
            net.minecraft.item.ItemStack s = mc.thePlayer.inventory.mainInventory[i];
            if (s == null || s.getItem() == null || !(s.getItem() instanceof ItemPotion)) continue;
            ItemPotion potion = (ItemPotion) s.getItem();
            if (!potion.isSplash(s.getMetadata())) continue;
            List<PotionEffect> effects = potion.getEffects(s);
            if (effects == null) continue;
            for (PotionEffect e : effects) {
                if (e.getPotionID() == Potion.heal.id) return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------- actions

    @Override
    public boolean emergencyCloseScreen() {
        // ONLY ever called when the helper exe is dead (the normal close is
        // a real key press through the exe). Uses the vanilla close paths so
        // the packets stay identical to a player closing the screen.
        final Minecraft mc = Minecraft.getMinecraft();
        return Boolean.TRUE.equals(onClientThread(new Callable<Boolean>() {
            public Boolean call() {
                GuiScreen cur = mc.currentScreen;
                if (cur instanceof GuiChat) {
                    mc.displayGuiScreen(null);      // chat close sends nothing
                } else if (cur instanceof GuiInventory && mc.thePlayer != null) {
                    mc.thePlayer.closeScreen();     // C0D CloseWindow(0)
                }
                return mc.currentScreen == null;
            }
        }, Boolean.FALSE));
    }

    // ------------------------------------------------------------- helpers

    private static RepairBrain.ItemView empty() {
        return new RepairBrain.ItemView(-1, 0, 0, 0);
    }

    private static RepairBrain.ItemView view(net.minecraft.item.ItemStack stack) {
        if (stack == null) return empty();
        return new RepairBrain.ItemView(
                Item.getIdFromItem(stack.getItem()),
                stack.stackSize,
                stack.getItemDamage(),
                stack.getMaxDamage());
    }

    private static Field theSlot() {
        if (!theSlotTried) {
            theSlotTried = true;
            try {
                theSlotField = ReflectionHelper.findField(GuiContainer.class,
                        "field_147006_u", "theSlot");
                theSlotField.setAccessible(true);
            } catch (Throwable t) {
                theSlotField = null;
            }
        }
        return theSlotField;
    }

    private static Field vanillaChatField() {
        if (!chatFieldTried) {
            chatFieldTried = true;
            try {
                chatFieldField = ReflectionHelper.findField(GuiChat.class,
                        "field_146415_a", "inputField");
                chatFieldField.setAccessible(true);
            } catch (Throwable t) {
                chatFieldField = null;
            }
        }
        return chatFieldField;
    }

    private static <T> T onClientThread(Callable<T> task, T fallback) {
        final Minecraft mc = Minecraft.getMinecraft();
        if ("Client thread".equals(Thread.currentThread().getName())) {
            try {
                return task.call();
            } catch (Exception e) {
                return fallback;
            }
        }
        try {
            FutureTask<T> future = new FutureTask<T>(task);
            mc.addScheduledTask(future);
            return future.get(800, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            return fallback;
        }
    }
}
