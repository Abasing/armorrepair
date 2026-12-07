package net.zaminmc.armorrepair.helper;

import java.io.IOException;

import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.inventory.GuiInventory;
import net.zaminmc.armorrepair.ArmorRepairConfig;

/**
 * The inventory screen a native exe flow opens for its swaps (v4.0.0,
 * config key {@code guardInput}, default on). The v4.2.0 macro step sends
 * the command with one key press and never opens a chat, so the guarded
 * chat screen is gone.
 *
 * This screen exists ONLY while a repair flow runs - the player's own
 * inventory (pressing E themselves) is always the vanilla one. While the
 * guarded screen is up:
 *
 *   - every mouse button is dead: mouseClicked / mouseClickMove /
 *     mouseReleased are no-ops. The flow never clicks - it hovers and
 *     presses hotbar digits - so nothing of the flow is lost, but an
 *     accidental click can no longer pick up, drag or drop an item
 *     mid-swap.
 *
 *   - keys are filtered through {@link InputGuard}: the escape and
 *     inventory keys always work (the player can always bail out), and
 *     the digit the flow announced goes through exactly once; every other
 *     key press is swallowed - including a stray Q (item drop on the
 *     hovered slot!) or another digit that would swap a random slot.
 *
 * The class extends the vanilla screen unchanged in every other respect:
 * same rendering, same slot layout, same close packets (C0D CloseWindow
 * via the vanilla EntityPlayerSP.closeScreen path).
 */
public final class GuardedScreens {

    private GuardedScreens() {
    }

    /**
     * Marker for every screen this mod can put up during a flow. The hosts
     * (exe-mode guard and the v4.4.6 packet-mode input lock) check this so
     * an already-replaced screen is never replaced again, and the input
     * lock's takeover leaves our own twins alone.
     */
    public interface ArmorRepairScreen {
        // marker only
    }

    /** The player's inventory, click-dead and key-filtered during a flow. */
    public static final class GuardedInventory extends GuiInventory
            implements ArmorRepairScreen {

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

    /**
     * v4.4.6: the PACKET-mode flow's screen - COMPLETELY dead. The packet
     * flow clicks through windowClick packets and presses no keys at all,
     * so unlike the exe twin nothing needs to pass through: every key is
     * swallowed (digits, Q, E) and every mouse action is dead. ONLY escape
     * closes the screen (the panic bail - the flow's bounded reopen
     * attempts take over from there). This is what keeps the player's
     * stray input from turning the swap/verify machinery into a reopen
     * loop or a corrupted verification (the live "inventory left open
     * longer / armor not equipped properly" report).
     */
    public static final class LockedInventory extends GuiInventory
            implements ArmorRepairScreen {

        public LockedInventory(EntityPlayerSP player) {
            super(player);
        }

        @Override
        protected void keyTyped(char typedChar, int keyCode) throws IOException {
            if (keyCode == 1) { // escape - the one panic key that always works
                this.mc.thePlayer.closeScreen();
                return;
            }
            // everything else is dead by design - the flow clicks via packets
        }

        @Override
        protected void mouseClicked(int mouseX, int mouseY, int mouseButton)
                throws IOException {
            // dead by design - see the class comment
        }

        @Override
        protected void mouseClickMove(int mouseX, int mouseY, int clickedMouseButton,
                                      long timeSinceLastClick) {
            // dead by design
        }

        @Override
        protected void mouseReleased(int mouseX, int mouseY, int state) {
            // dead by design
        }
    }
}
