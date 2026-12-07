package net.zaminmc.armorrepair.helper;

/**
 * v4.4.0 INPUT LOCK - the PURE state machine (no Minecraft types in this
 * class on purpose: the headless test JVM has no Minecraft classes, and the
 * class verifier loads every type named in a method's stack map frames -
 * so the Minecraft-touching half lives in {@link FlowLockHost}).
 *
 * While a PACKET-mode repair flow is in a click phase (relocate / move /
 * verify / restore - the phases that keep the inventory screen open and
 * send the window clicks), the player's own keyboard and mouse are dead:
 *
 *   1. SCREEN: every inventory screen opened while the lock is active is
 *      swapped for {@link GuardedScreens.LockedInventory} - click-dead and
 *      key-dead, ONLY escape bails out (the panic hatch stays). GuiChat
 *      opens are canceled outright (a T press mid-grab is an accident).
 *      A screen the PLAYER opened themselves (allowed during the watch) is
 *      taken over the same way when a phase begins - unless they hold an
 *      item on their cursor, which a screen swap would misplace.
 *
 *   2. MOUSE: in-game mouse events are canceled while the lock is on -
 *      Forge 1.8.9 posts {@code MouseEvent} in the mouse loop and skips the
 *      WHOLE vanilla processing when it is canceled (no setKeyBindState, no
 *      onTick - attack/use/pick never fire). Bytecode-verified against the
 *      shipped forgeBin (postMouseEvent -> ifeq continue).
 *
 *   3. KEYS: 1.8.9 has NO cancelable keyboard hook (setKeyBindState runs
 *      unconditionally, FML's KeyInputEvent fires after the fact and is not
 *      cancelable). The counter-move is {@link KeyBinding#unPressAllKeys()}
 *      every client tick while locked: all POLLED consumers lose the race -
 *      movement input (WASD/jump/sneak) and the Q item drop are read in the
 *      world tick which runs BEFORE the input loops of the next tick, so
 *      the unpress beats them. The few consumers inside runTick itself
 *      (chat T, inventory E) are covered by layer 1's screen rules; hotbar
 *      digits only change the selected held slot, which the flow re-asserts
 *      and finally restores anyway.
 *
 * The lock is OFF during the wear-back watch (S_WATCH) - the player must be
 * able to play, fight and repair. It also self-releases after
 * {@link #VALVE_MS}: a player frozen for 15 s means something went wrong,
 * and playing freely beats a stuck flow. Every phase is bounded by retries
 * and delays, so the valve is insurance, not a regular path.
 */
public final class FlowInputLock {

    /** Hard safety valve: the player is never frozen longer than this. */
    public static final long VALVE_MS = 15000;

    private static boolean active;
    private static boolean valveReleased;
    private static long activeSinceMs;

    private FlowInputLock() {
    }

    /**
     * The host calls this once per client tick with the phase decision
     * (brain click phase + guiAssist + config + packet mode). Transitions
     * reset the valve; the transition LOGGING lives in the host (this class
     * stays free of Minecraft/log types for the headless verifier).
     */
    public static void setActive(boolean on) {
        if (on && !active) {
            active = true;
            valveReleased = false;
            activeSinceMs = System.currentTimeMillis();
        } else if (!on && active) {
            active = false;
        }
    }

    /** True while the lock holds the player's input (valve included). */
    public static boolean isActive() {
        return active;
    }

    /** True when the 15 s valve had to release the player mid-phase. */
    public static boolean isValveReleased() {
        return valveReleased;
    }

    /** Marks the valve released when the lock ran longer than VALVE_MS. */
    public static void checkValve() {
        if (active && !valveReleased
                && System.currentTimeMillis() - activeSinceMs >= VALVE_MS) {
            valveReleased = true;
        }
    }

    /**
     * Layer 2: the host cancels in-game mouse events while this returns true
     * (no screen is open - with a screen up, mouse events never reach the
     * in-game loop anyway).
     */
    public static boolean shouldCancelMouse() {
        return active && !valveReleased;
    }
}
