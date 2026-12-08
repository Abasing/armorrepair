package net.zaminmc.armorrepair.helper;

import net.zaminmc.armorrepair.RepairBrain;

/**
 * The seam between the pure exe-flow engine ({@link NativeFlow}) and the
 * live Minecraft client. Everything the flow needs to KNOW about the game
 * comes through here - the flow never touches Minecraft classes itself,
 * which is what makes the headless end-to-end test possible: the test
 * implements this interface with a faithful simulator of the vanilla
 * 1.8.9 mechanics and runs the REAL flow logic against it.
 *
 * All reads are designed to be called from the ArmorRepair-Native executor
 * thread. The production implementation ({@link McPort}) hops to the client
 * thread for the reads that need consistent layout state ({@link #slotGuiPoint},
 * {@link #emergencyCloseScreen}) and reads simple fields (screen kind, item
 * views, hovered slot, chat text) directly - such a read can see a state that
 * is at most one frame old, which the flow's polling design absorbs; it never
 * MUTATES game state off-thread.
 */
public interface GamePort {

    int SCREEN_NONE = 0;
    int SCREEN_INVENTORY = 1; // the player's own inventory (guarded twin included)
    int SCREEN_CHAT = 2;      // the chat box (guarded twin included)
    int SCREEN_OTHER = 3;     // any other screen (chest, book, menu, ...)

    /** False when the player is gone/dead; the flow resets. */
    boolean playerActive();

    /** Which screen is currently open ({@code SCREEN_*}). */
    int screenKind();

    /** Short diagnostic name of the open screen ("GuiChest", "none", ...). */
    String screenName();

    /** Currently selected hotbar index (0-8), -1 when unknown. */
    int heldSlot();

    /** Server-synced view of a hotbar slot (index 0-8). */
    RepairBrain.ItemView hotbarView(int hotbarIndex);

    /** Server-synced view of an armor slot (armorIndex 0=helmet..3=boots). */
    RepairBrain.ItemView armorView(int armorIndex);

    /**
     * The container slot the game itself considers hovered right now
     * (vanilla {@code GuiContainer.theSlot}), or -1 when none/unknown.
     * This is the ground truth the flow verifies BEFORE pressing a digit.
     */
    int hoveredContainerSlot();

    /**
     * The center of a container slot in GUI units, anchored to the LIVE
     * open inventory screen: {@code {guiX, guiY, scaledWidth, scaledHeight}}.
     * Null when the inventory screen is not open.
     */
    int[] slotGuiPoint(int containerSlot);

    /**
     * One authoritative snapshot of the Minecraft side of the coordinate
     * chain, taken on the client thread while {@code containerSlot} is the
     * intended target: mc version, screen class, container window id,
     * requested slot, expected item, GUI scale setting, GuiScreen dims,
     * ScaledResolution dims, LWJGL display dims, current LWJGL mouse
     * position, the LIVE container guiLeft/guiTop and the computed slot
     * center - as {@code key=value} strings (the flow logs them prefixed
     * [AR-DIAG]). Null when the inventory screen is not open.
     */
    String[] coordDiagnostics(int containerSlot);

    /** Windows VK of a hotbar slot's keybind, or -1 when mouse-bound. */
    int hotbarKeyVk(int slot);

    /** LWJGL keycode of a hotbar slot's keybind (guard announcements). */
    int hotbarKeyLwjgl(int slot);

    /** Windows VK of the inventory keybind (open/close the inventory). */
    int inventoryKeyVk();

    /** LWJGL keycode of the inventory keybind. */
    int inventoryKeyLwjgl();

    /**
     * v4.3.0: Windows VK of the DROP keybind (default Q - the vanilla
     * "drop one item" key the bottle drop presses). -1 when mouse-bound.
     */
    int dropKeyVk();

    /**
     * Windows VK of the repair MACRO keybind (v4.2.0: the one key press
     * that sends the repair command - the flow taps it through the exe and
     * verifies the send through {@link MacroSend}). -1 when mouse-bound.
     */
    int macroKeyVk();

    /**
     * v4.2.1 SAFETY NET for the macro step, called once when the posted
     * macro key press produced no send within the verification window (the
     * live 4.2.0-17 run: 15/15 flows - an environment where the posted key
     * never ticks the keybind).
     *
     * Must run ON THE CLIENT THREAD and be the exact same send the tick
     * drain makes: the GuiScreen.sendChatMessage mirror (chat history +
     * ClientCommandHandler gate + {@code sendChatMessage} -> C01
     * ChatMessage) - the server sees the identical packet either way, so
     * the flow's packet-level verification ({@link MacroSend}) stays
     * authoritative.
     *
     * Race discipline (all on the client thread): first re-check
     * {@link MacroSend#arrivedAfter} (the drain may have sent in the last
     * tick), then DRAIN any already-ticked presses (they must not
     * double-send later), then open the suppression window via
     * {@link MacroSend#noteDirectSend}, then send + record.
     *
     * @param command the exact command to send
     * @param fromMs  the flow's press timestamp (for the arrivedAfter re-check)
     * @return true when the command went out (directly or the drain had
     *         already sent it); false when refused (screen open, player
     *         gone, client thread dead) - the flow then aborts with the
     *         drain's diagnostics
     */
    boolean directSendCommand(String command, long fromMs);

    /**
     * First hotbar slot holding a splash potion of healing, or -1. Hotbar
     * only - inventory potions cannot be thrown mid-fight.
     */
    int healPotionHotbarSlot();

    /**
     * LAST-RESORT mod-side close of a screen the flow left open (only ever
     * called when the helper exe is dead - the normal close path is a real
     * key press through the exe). Returns true when no screen is left open.
     */
    boolean emergencyCloseScreen();

    /**
     * v4.6.0: true when the player's CURRENT crosshair is safe for a
     * right-click use action (the wear-back's equip click): no entity in
     * reach (an interactAt would consume the click) and no activatable
     * block in reach (containers, doors, buttons, ... - onBlockActivated
     * consumes the click before the use falls through to the held item).
     * This is a READ only - the click itself is a real use action through
     * the exe; a false answer sends the flow to the inventory swap.
     */
    boolean crosshairSafeForUse();
}
