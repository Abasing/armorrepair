package net.zaminmc.armorrepair.helper;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.inventory.GuiContainer;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemPotion;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MovingObjectPosition;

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
 * (gameSettings keybinds, container slots, inventory arrays). The one
 * private vanilla member the flow must read - {@code GuiContainer.theSlot}
 * - can only be reached reflectively, so BOTH names are passed (SRG for
 * production, MCP for the dev workspace).
 */
public final class McPort implements GamePort {

    /** Singleton - the port is stateless. */
    public static final McPort INSTANCE = new McPort();

    /** GuiContainer.theSlot - SRG name first, then MCP name. */
    private static Field theSlotField;
    private static boolean theSlotTried;

    /** GuiContainer.guiLeft/guiTop - SRG name first, then MCP name. */
    private static Field guiLeftField;
    private static Field guiTopField;
    private static boolean guiOriginTried;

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
                GuiContainer container = (GuiContainer) s;
                net.minecraft.inventory.Slot slot =
                        container.inventorySlots.getSlot(containerSlot);
                int[] origin = containerGuiOrigin(container);
                return new int[]{
                        origin[0] + slot.xDisplayPosition + 8,   // slot center (16x16 art)
                        origin[1] + slot.yDisplayPosition + 8,
                        s.width, s.height};
            }
        }, null);
    }

    /**
     * The LIVE guiLeft/guiTop of the open container, read from the screen
     * instance itself - never re-derived from (width - 176) / 2.
     *
     * WHY (the live 4.2.0-14 hover-failure root cause, confirmed by pixel
     * measurement on the user's screenshot): vanilla 1.8.9 GuiInventory
     * extends InventoryEffectRenderer, whose initGui re-anchors the whole
     * container whenever the player has ANY active potion effect:
     *
     *   this.guiLeft = 160 + (this.width - this.xSize - 200) / 2;
     *
     * (InventoryEffectRenderer.updateActivePotionEffects; the effect list
     * is drawn at guiLeft - 124, so the container moves RIGHT to make
     * room). The old code recomputed the plain centering instead of reading
     * the field, so with Strength II active the aim landed exactly
     * 60 GUI px (120 real px at scale 2) LEFT of the real helmet slot:
     * live evidence - framebuffer 1920x1137 at GUI scale 2, helmet slot
     * center measured at (938,433), the mod's aim (816,434) - the cursor
     * sat on the vanilla "Strength II" potion panel left of the GUI, the
     * game reported "no slot as hovered" and the verified hover correctly
     * refused to press the digit. The shift is proportional to the GUI
     * scale, which is why changing the scale never fixed it, and it only
     * reproduces while a potion effect is running. Reading the LIVE fields
     * is also correct for every other layout condition (no effects,
     * GuiContainerCreative, resizes, other containers) by construction.
     */
    private static int[] containerGuiOrigin(GuiContainer container) {
        if (!guiOriginTried) {
            guiOriginTried = true;
            try {
                guiLeftField = ReflectionHelper.findField(GuiContainer.class,
                        "field_147003_i", "guiLeft");
                guiTopField = ReflectionHelper.findField(GuiContainer.class,
                        "field_147009_r", "guiTop");
                guiLeftField.setAccessible(true);
                guiTopField.setAccessible(true);
            } catch (Throwable t) {
                guiLeftField = null;
                guiTopField = null;
            }
        }
        if (guiLeftField != null && guiTopField != null) {
            try {
                return new int[]{
                        guiLeftField.getInt(container),
                        guiTopField.getInt(container)};
            } catch (Throwable t) {
                // fall through to the plain-centering fallback
            }
        }
        // reflection unavailable (should never happen on Forge 1.8.9): the
        // no-effects centering is the best guess left
        return new int[]{
                (container.width - 176) / 2,
                (container.height - 166) / 2};
    }

    /**
     * The authoritative Minecraft-side coordinate snapshot for
     * [AR-DIAG] (see {@link #slotGuiPoint} for why the LIVE container
     * fields are read). Everything the geometry chain consumes is
     * measured, nothing derived twice: display + scaled + GuiScreen
     * dimensions, the LWJGL mouse position, the live container origin and
     * the resulting slot center.
     */
    @Override
    public String[] coordDiagnostics(final int containerSlot) {
        return onClientThread(new Callable<String[]>() {
            public String[] call() {
                Minecraft mc = Minecraft.getMinecraft();
                GuiScreen s = mc.currentScreen;
                if (!(s instanceof GuiContainer) || mc.thePlayer == null) return null;
                GuiContainer container = (GuiContainer) s;
                List<String> out = new ArrayList<String>();
                out.add("mc=" + mc.getVersion());
                out.add("screen=" + s.getClass().getSimpleName());
                out.add("windowId=" + mc.thePlayer.openContainer.windowId);
                out.add("slot=" + containerSlot);
                net.minecraft.inventory.Slot slot =
                        container.inventorySlots.getSlot(containerSlot);
                net.minecraft.item.ItemStack stack = slot.getStack();
                out.add("expected=" + (stack == null ? "empty" : stack.getDisplayName()));
                out.add("guiScale=" + mc.gameSettings.guiScale);
                out.add("guiW=" + s.width + " guiH=" + s.height);
                net.minecraft.client.gui.ScaledResolution sr =
                        new net.minecraft.client.gui.ScaledResolution(mc);
                out.add("scaledW=" + sr.getScaledWidth()
                        + " scaledH=" + sr.getScaledHeight());
                out.add("displayW=" + org.lwjgl.opengl.Display.getWidth()
                        + " displayH=" + org.lwjgl.opengl.Display.getHeight());
                // LWJGL reports the mouse in window-client pixels with Y
                // running BOTTOM-UP - recorded as-is for the readback chain
                out.add("mouseX=" + org.lwjgl.input.Mouse.getX());
                out.add("mouseYBottomUp=" + org.lwjgl.input.Mouse.getY());
                int[] origin = containerGuiOrigin(container);
                out.add("guiLeft=" + origin[0] + " guiTop=" + origin[1]);
                out.add("slotPoint=" + (origin[0] + slot.xDisplayPosition + 8)
                        + "," + (origin[1] + slot.yDisplayPosition + 8));
                return out.toArray(new String[0]);
            }
        }, null);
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
    public int dropKeyVk() {
        try {
            return WinKeys.map(Minecraft.getMinecraft().gameSettings.keyBindDrop.getKeyCode());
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

    /**
     * v4.2.1: the macro step's direct-mirror fallback - the EXACT send the
     * tick drain makes, executed on the client thread, with the drain-vs-
     * fallback double-send race closed on both sides (already-ticked
     * presses are drained here; presses that tick afterwards are consumed
     * by the drain through the suppression window).
     */
    @Override
    public boolean directSendCommand(final String command, final long fromMs) {
        return Boolean.TRUE.equals(onClientThread(new Callable<Boolean>() {
            public Boolean call() {
                final Minecraft mc = Minecraft.getMinecraft();
                if (MacroSend.arrivedAfter(fromMs, command)) {
                    return Boolean.TRUE;   // the drain sent it in the meantime
                }
                if (mc.thePlayer == null || mc.currentScreen != null) {
                    MacroSend.notePressSwallowed(mc.currentScreen == null ? null
                            : mc.currentScreen.getClass().getSimpleName());
                    return Boolean.FALSE;  // same gate the drain applies
                }
                while (RepairMacro.MACRO.isPressed()) {
                    // drain late-ticked presses so the next tick's drain
                    // cannot double-send them after ours
                }
                MacroSend.noteDirectSend();
                // the exact mirror of GuiScreen.sendChatMessage(msg, true)
                // - the same three steps a chat Enter runs, in the same
                // order (byte-identical to the tick drain's send)
                mc.ingameGUI.getChatGUI().addToSentMessages(command);
                if (net.minecraftforge.client.ClientCommandHandler.instance
                        .executeCommand(mc.thePlayer, command) == 0) {
                    mc.thePlayer.sendChatMessage(command);
                }
                MacroSend.record(command, "direct-mirror");
                return Boolean.TRUE;
            }
        }, Boolean.FALSE));
    }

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

    /**
     * v4.6.0: the crosshair read for the wear-back's right-click equip.
     * The ray result decides: MISS (or no ray at all) is safe, an ENTITY
     * is not (interactAt would trade/sit instead of equipping), a BLOCK is
     * safe unless it is one of the activatable kinds whose
     * onBlockActivated consumes the right-click (containers, doors,
     * buttons, ...). Everything is read on the caller's thread - the ray
     * state is one frame old at worst, and the flow re-verifies the equip
     * after the click anyway.
     */
    @Override
    public boolean crosshairSafeForUse() {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc.thePlayer == null || mc.theWorld == null) return false;
            MovingObjectPosition mop = mc.objectMouseOver;
            if (mop == null) return true;
            if (mop.typeOfHit == MovingObjectPosition.MovingObjectType.ENTITY) {
                return false;   // interactAt would consume the click
            }
            if (mop.typeOfHit != MovingObjectPosition.MovingObjectType.BLOCK) {
                return true;    // MISS - nothing consumes the click
            }
            BlockPos pos = mop.getBlockPos();
            if (pos == null) return true;
            net.minecraft.block.Block block = mc.theWorld.getBlockState(pos).getBlock();
            return !isActivatableBlock(block);
        } catch (Throwable t) {
            return false;   // unsure - the safe answer is the inventory fallback
        }
    }

    /**
     * The activatable-block denylist: every 1.8.9 block whose
     * onBlockActivated consumes a right-click instead of letting the use
     * fall through to the held item (the instanceof checks cover the
     * variants - both buttons, both door halves, weighted plates, ...).
     * A block missing from this list is not dangerous: the wear-back
     * verifies the equip and falls back to the inventory swap; the worst
     * case is one consumed click on an exotic block, which the debug log
     * records.
     */
    private static boolean isActivatableBlock(net.minecraft.block.Block block) {
        return block instanceof net.minecraft.block.BlockContainer          // chests, furnaces, dispensers, hoppers, droppers, brewing, enchanting, beacon, command
                || block instanceof net.minecraft.block.BlockEnderChest
                || block instanceof net.minecraft.block.BlockWorkbench
                || block instanceof net.minecraft.block.BlockAnvil
                || block instanceof net.minecraft.block.BlockBed
                || block instanceof net.minecraft.block.BlockButton
                || block instanceof net.minecraft.block.BlockLever
                || block instanceof net.minecraft.block.BlockDoor
                || block instanceof net.minecraft.block.BlockTrapDoor
                || block instanceof net.minecraft.block.BlockFenceGate
                || block instanceof net.minecraft.block.BlockBasePressurePlate
                || block instanceof net.minecraft.block.BlockNote
                || block instanceof net.minecraft.block.BlockJukebox
                || block instanceof net.minecraft.block.BlockRedstoneRepeater
                || block instanceof net.minecraft.block.BlockRedstoneComparator
                || block instanceof net.minecraft.block.BlockFlowerPot
                || block instanceof net.minecraft.block.BlockCake;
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
