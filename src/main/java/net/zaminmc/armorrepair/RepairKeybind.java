package net.zaminmc.armorrepair;

import net.minecraft.client.settings.KeyBinding;
import net.minecraftforge.fml.client.registry.ClientRegistry;

import org.lwjgl.input.Keyboard;

/**
 * The "repair armor" keybind (default Y, rebindable under Options - Controls -
 * Armor Repair). v4.0.0 replaces the old automatic durability scan: every
 * trigger repairs exactly ONE piece - the equipped piece with the lowest
 * remaining durability.
 *
 * v4.1.0 DOUBLE-PRESS SAFETY (config {@code requireDoublePress}, default on,
 * runtime command /armorrepair safety): a single accidental press does
 * NOTHING - the flow only starts when the key is pressed TWICE within
 * {@link #DOUBLE_PRESS_WINDOW_MS} (double-Y, like double-clicking). The first
 * press of a pair draws one gray hint line ("Press Y again to repair") so the
 * feature cannot look broken. Turn it off for single-press triggering.
 *
 * Spam protection (an accidental hammer must never trigger a burst of flows):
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
            new KeyBinding("key.armorrepair.repair", Keyboard.KEY_Y, CATEGORY);

    /** Window in which the second press of a double-press must land. */
    public static final long DOUBLE_PRESS_WINDOW_MS = 500;

    /** Timestamp of the press that is waiting for its confirming second press. */
    private static long firstPressMs = -1L;
    /** One-shot flag: the hint for the current pending press was not shown yet. */
    private static boolean hintArmed;

    private RepairKeybind() {
    }

    /** Register the keybind (called once from the mod's init phase). */
    public static void register() {
        ClientRegistry.registerKeyBinding(REPAIR);
    }

    /**
     * Consume keypresses and decide whether a repair flow may start NOW.
     *
     * With {@code requireDoublePress} off (or already satisfied) exactly one
     * trigger is returned per burst; every further queued press is drained
     * (dropped by design) so a held or hammered key can never queue a burst
     * of flows. With double-press safety on, the FIRST press only arms the
     * trigger (and offers a hint via {@link #takeHint()}); the flow starts on
     * the second press inside the window.
     *
     * @return true when exactly one repair should be triggered now
     */
    public static boolean consumePress() {
        boolean anyPress = false;
        while (REPAIR.isPressed()) {
            anyPress = true; // drain: extra presses are dropped by design
        }
        if (!anyPress) return false;

        if (!ArmorRepairConfig.requireDoublePress) {
            return true; // single-press mode
        }
        long now = System.currentTimeMillis();
        if (firstPressMs > 0L && now - firstPressMs <= DOUBLE_PRESS_WINDOW_MS) {
            firstPressMs = -1L; // the pair is complete - fire once
            hintArmed = false;
            return true;
        }
        firstPressMs = now; // first press of a (potential) pair - arm it
        hintArmed = true;
        return false;
    }

    /**
     * One-shot hint for the press that is currently waiting for its second
     * press: true exactly once per armed first press (the host shows the
     * gray "press again" line), false afterwards.
     */
    public static boolean takeHint() {
        if (hintArmed) {
            hintArmed = false;
            return true;
        }
        return false;
    }

    /** True while a first press is inside the double-press window. */
    public static boolean isAwaitingSecondPress() {
        return firstPressMs > 0L
                && System.currentTimeMillis() - firstPressMs <= DOUBLE_PRESS_WINDOW_MS;
    }

    /** Human-readable name of the bound key, for /armorrepair status. */
    public static String name() {
        return Keyboard.getKeyName(REPAIR.getKeyCode());
    }
}
