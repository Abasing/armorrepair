package net.zaminmc.armorrepair;

import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.fml.client.registry.ClientRegistry;

import org.lwjgl.input.Keyboard;

import net.zaminmc.armorrepair.helper.MacroSend;

/**
 * The repair MACRO keybind (default TAB, rebindable under Options >
 * Controls > Armor Repair): a real key press whose ONLY action is sending
 * the configured repair command ({@code command}, default "/repair hand")
 * - the exact packet a chat Enter would send, without opening the chat at
 * all.
 *
 * v4.2.0 replaces the exe flow's typing step (chat key + WM_CHAR run +
 * field read-back + Enter) with ONE key press: the flow taps THIS key
 * through the helper exe, the vanilla runTick keyboard path ticks the
 * keybind, and the drain below sends the command on the client thread and
 * records it in {@link MacroSend} for the flow to verify. The whole
 * WM_CHAR surface (the audit's TranslateMessage/retained-merge analysis)
 * is off the flow's critical path - a key press is one message pair, the
 * synthesized WM_CHAR is absorbed by the retained-event merge and unused
 * by the keycode branch (WinPump pins that mechanism).
 *
 * The SEND is a byte-level mirror of the vanilla chat Enter path - Forge
 * 1.8.9 {@code GuiScreen.sendChatMessage(msg, true)}, bytecode-verified
 * against the shipped forgeBin (forge-1.8.9-11.15.1.2318):
 *
 * <pre>
 *   addToSentMessages(msg);                       // chat up-arrow history
 *   if (ClientCommandHandler.instance.executeCommand(mc.thePlayer, msg) != 0) return;
 *   mc.thePlayer.sendChatMessage(msg);            // C01PacketChatMessage
 * </pre>
 *
 * executeCommand returns 0 silently for anything that is not a client-side
 * command (verified in the same bytecode - the null check returns before
 * any error message), so a server-side "/repair hand" falls through to the
 * C01 packet exactly like a typed line. What the server sees is
 * indistinguishable from a player typing the command into the chat and
 * pressing Enter - because it IS the same packet built by the same code.
 *
 * Vanilla gating, kept exact: Minecraft.runTick only feeds
 * KeyBinding.onTick while no screen is open ({@code currentScreen == null
 * || currentScreen.allowUserInput}) - a press while ANY screen is up is
 * swallowed by that screen's handleKeyboardInput and never queues, so the
 * send can only ever happen in-game, exactly like a chat message a player
 * types. The drain runs every client tick INCLUDING while a flow runs:
 * the flow's own macro press arrives through this path.
 *
 * Side note on the default key: TAB is also the vanilla player-list key -
 * a macro press makes the list flash for the hold duration (~18 ms through
 * the exe). Cosmetic only; rebind the key if it bothers you.
 */
public final class RepairMacro {

    public static final KeyBinding MACRO =
            new KeyBinding("key.armorrepair.repairmacro", Keyboard.KEY_TAB,
                    RepairKeybind.CATEGORY);

    private RepairMacro() {
    }

    /** Register the keybind (called once from the mod's init phase). */
    public static void register() {
        ClientRegistry.registerKeyBinding(MACRO);
    }

    /**
     * Drain keypresses and send the command - called once per client tick
     * (TickEvent Phase END) by {@link ArmorRepairHandler}.
     *
     * The drain consumes the whole queued burst and sends ONCE per tick
     * (vanilla keybind semantics: one press = one send; a hammered key
     * sends per press exactly like typing the command per press would).
     * The currentScreen check is belt-and-braces: vanilla cannot even tick
     * the keybind while a screen is up, but the drain must not act on a
     * stale burst either.
     *
     * v4.2.1: every ticked press is counted and every swallowed press is
     * recorded (with the screen that ate it) so the flow's abort message
     * names the exact stage; and while the direct-mirror fallback's
     * suppression window is open the drain only CONSUMES presses - a
     * keybind press that finally ticks after the fallback sent must not
     * produce a second C01.
     *
     * @return true when a send happened (for the debug log)
     */
    public static boolean consumeAndSend(Minecraft mc, EntityPlayerSP player,
                                         String command) {
        boolean anyPress = false;
        while (MACRO.isPressed()) {
            anyPress = true; // drain: one send per tick-burst
        }
        if (!anyPress) {
            return false;
        }
        MacroSend.notePressTicked();
        if (command == null || command.isEmpty()) {
            return false;
        }
        if (mc.currentScreen != null || mc.thePlayer == null) {
            MacroSend.notePressSwallowed(mc.currentScreen == null ? null
                    : mc.currentScreen.getClass().getSimpleName());
            return false; // in-game only - see the vanilla gating note above
        }
        if (MacroSend.isPressSendSuppressed()) {
            return false; // a direct-mirror send just went out - consume only
        }
        // the exact mirror of GuiScreen.sendChatMessage(msg, true) - the
        // same three steps a chat Enter runs, in the same order
        mc.ingameGUI.getChatGUI().addToSentMessages(command);
        if (ClientCommandHandler.instance.executeCommand(player, command) == 0) {
            player.sendChatMessage(command);
        }
        MacroSend.record(command);
        return true;
    }

    /** Human-readable name of the bound key, for /armorrepair status. */
    public static String name() {
        return Keyboard.getKeyName(MACRO.getKeyCode());
    }
}
