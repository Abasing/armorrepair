package net.zaminmc.armorrepair.helper;

import java.io.IOException;

import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.minecraft.client.gui.GuiChat;
import net.zaminmc.armorrepair.ArmorRepairConfig;

/**
 * The inventory and chat screens a native exe flow opens for its swaps and
 * typing (v4.0.0, config key {@code guardInput}, default on).
 *
 * These screens exist ONLY while a repair flow runs - the player's own
 * screens (pressing E or T themselves) are always the vanilla ones. While a
 * guarded screen is up:
 *
 *   - every mouse button is dead: mouseClicked / mouseClickMove /
 *     mouseReleased are no-ops. The flow never clicks - it hovers and presses
 *     hotbar digits - so nothing of the flow is lost, but an accidental click
 *     can no longer pick up, drag or drop an item mid-swap.
 *
 *   - keys are filtered through {@link InputGuard}: the escape and inventory
 *     keys always work (the player can always bail out), everything the flow
 *     announced (the hotbar digit over the armor slot, the command's
 *     characters, the Enter) goes through exactly once, and every other key
 *     press is swallowed - including a stray Q (item drop on the hovered
 *     slot!) or another digit that would swap a random slot.
 *
 * Both classes extend the vanilla screens unchanged in every other respect:
 * same rendering, same slot layout, same close packets (C0D CloseWindow via
 * the vanilla EntityPlayerSP.closeScreen path).
 */
public final class GuardedScreens {

    private GuardedScreens() {
    }

    /** The player's inventory, click-dead and key-filtered during a flow. */
    public static final class GuardedInventory extends GuiInventory {

        public GuardedInventory(EntityPlayerSP player) {
            super(player);
        }

        @Override
        protected void keyTyped(char typedChar, int keyCode) throws IOException {
            // vanilla GuiContainer.keyTyped closes on Esc and the inventory
            // key - that escape hatch must ALWAYS work (panic button)
            if (keyCode == 1 || keyCode == this.mc.gameSettings.keyBindInventory.getKeyCode()) {
                this.mc.thePlayer.closeScreen();
                return;
            }
            if (!ArmorRepairConfig.guardInput) {
                super.keyTyped(typedChar, keyCode); // guard disabled: vanilla behavior
                return;
            }
            // the flow's announced digit reaches GuiContainer.checkHotbarKeys
            // through super; everything else is swallowed
            if (InputGuard.isActive() && InputGuard.consumeKey(keyCode)) {
                super.keyTyped(typedChar, keyCode);
            }
        }

        @Override
        protected void mouseClicked(int mouseX, int mouseY, int mouseButton)
                throws IOException {
            if (!ArmorRepairConfig.guardInput) {
                super.mouseClicked(mouseX, mouseY, mouseButton);
            }
            // else dead by design - the exe flow hovers and presses digits,
            // it never clicks
        }

        @Override
        protected void mouseClickMove(int mouseX, int mouseY, int clickedMouseButton, long timeSinceLastClick) {
            if (!ArmorRepairConfig.guardInput) {
                super.mouseClickMove(mouseX, mouseY, clickedMouseButton, timeSinceLastClick);
            }
        }

        @Override
        protected void mouseReleased(int mouseX, int mouseY, int state) {
            if (!ArmorRepairConfig.guardInput) {
                super.mouseReleased(mouseX, mouseY, state);
            }
        }
    }

    /** The chat box the flow types the repair command into, key-filtered. */
    public static final class GuardedChat extends GuiChat {

        public GuardedChat() {
            super();
        }

        @Override
        protected void keyTyped(char typedChar, int keyCode) throws IOException {
            // vanilla GuiChat.keyTyped closes on Esc - always allowed
            if (keyCode == 1) {
                this.mc.displayGuiScreen(null);
                return;
            }
            if (!ArmorRepairConfig.guardInput) {
                super.keyTyped(typedChar, keyCode); // guard disabled: vanilla behavior
                return;
            }
            // the flow's command characters (WM_CHAR) and its Enter key go
            // through super exactly once; everything else is swallowed
            if (InputGuard.isActive()
                    && (InputGuard.consumeChar(typedChar) || InputGuard.consumeKey(keyCode))) {
                super.keyTyped(typedChar, keyCode);
            }
        }

        /** The current input line, verified by the flow before pressing Enter. */
        public String inputText() {
            return this.inputField.getText();
        }
    }
}
