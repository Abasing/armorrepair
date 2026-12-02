package net.zaminmc.armorrepair;

import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.fml.client.registry.ClientRegistry;

import org.lwjgl.input.Keyboard;

/**
 * The "repair armor" keybind (default R, rebindable under Options - Controls -
 * Armor Repair). v4.0.0 replaces the old automatic durability scan: every
 * press repairs exactly ONE piece - the equipped piece with the lowest
 * remaining durability.
 *
 * Spam protection (an accidental double press must never trigger two flows):
 *   1. presses are only counted while no screen is open (vanilla behaviour -
 *      an open inventory or chat swallows the key),
 *   2. {@link #consumePress()} drains every queued press at once, so presses
 *      held/hammered during a running flow do not queue up behind it,
 *   3. the brain additionally enforces a short cooldown after every flow
 *      ({@code cooldownTicks}, default 1 s) and ignores presses while a flow
 *      is already running.
 */
public final class RepairKeybind {

    public static final String CATEGORY = "key.categories.armorrepair";

    public static final KeyBinding REPAIR =
            new KeyBinding("key.armorrepair.repair", Keyboard.KEY_R, CATEGORY);

    private RepairKeybind() {
    }

    /** Register the keybind (called once from the mod's init phase). */
    public static void register() {
        ClientRegistry.registerKeyBinding(REPAIR);
    }

    /**
     * Consume one keypress and drop everything queued behind it.
     *
     * @return true when exactly one repair should be triggered now
     */
    public static boolean consumePress() {
        if (!REPAIR.isPressed()) {
            return false;
        }
        // a key held down or hammered queues extra press counts - drain them
        // so a finished flow is not followed by a burst of stale triggers
        while (REPAIR.isPressed()) {
            // dropped by design (spam protection)
        }
        return true;
    }

    /** Human-readable name of the bound key, for /armorrepair status. */
    public static String name() {
        return Keyboard.getKeyName(REPAIR.getKeyCode());
    }
}
