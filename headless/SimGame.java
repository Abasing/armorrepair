package net.zaminmc.armorrepair.helper;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import net.zaminmc.armorrepair.RepairBrain;

/**
 * THE HEADLESS LIVE GAME - a faithful model of the vanilla 1.8.9 client
 * mechanics the exe flow depends on, implementing {@link GamePort} so the
 * REAL {@link NativeFlow} logic can be driven end to end without a
 * Minecraft window ("headless live test").
 *
 * Every mechanic below was taken from the decompiled 1.8.9 sources, not
 * from memory (see docs/ENGINEERING_LOG.md):
 *
 * Two layers, split exactly like the real machine:
 *   - {@link WinPump} (OS/LWJGL): the thread message queue, the native
 *     PeekMessage/TranslateMessage/DispatchMessage pump and WindowsKeyboard
 *     (the retained-event merge, the per-VK dedup) - everything between
 *     the helper exe's PostMessageW calls and a Keyboard event.
 *   - {@link SimGame} (vanilla client, this file): Minecraft.runTick's
 *     event routing and post-batch keybind polling, GuiScreen/
 *     GuiContainer/GuiChat keyTyped, GuiTextField + ChatAllowedCharacters,
 *     Container.slotClick mode 2.
 *
 * The vanilla mechanics pinned here:
 *
 *   - runTick key handling (currentScreen == null): every DOWN event ticks
 *     its KeyBinding; the ACTIONS (inventory key -> C16 + GuiInventory,
 *     chat key -> GuiChat, hotbar digits -> inventory.currentItem + C09)
 *     happen only AFTER the whole batch, via the isPressed() polling that
 *     opens the chat too - which is why a chat-opening T can never type
 *     its own 't' into the freshly opened field (the merged key event was
 *     consumed in-game, before the screen existed).
 *   - a screen open at frame start drains the whole batch itself
 *     (GuiScreen.handleInput -> handleKeyboardInput): keyTyped(char, key)
 *     fires on DOWN events only; GuiContainer.keyTyped closes on
 *     ESC/inventory key (EntityPlayerSP.closeScreen -> C0D) and routes
 *     digits to checkHotbarKeys; GuiChat sends on key 28/156 and types
 *     every other event's char through GuiTextField's default case
 *     (ChatAllowedCharacters filter).
 *   - checkHotbarKeys: with nothing held on the cursor and a slot hovered,
 *     the digit swaps THE HOVERED SLOT with the hotbar slot (windowClick
 *     mode 2).
 *   - Container.slotClick mode 2 (verified line by line): the clicked stack
 *     goes to the hotbar slot; when the displaced hotbar item cannot enter
 *     the clicked slot it is RELOCATED through getFirstEmptyStack (hotbar
 *     scanned FIRST) - the v1.x "sword jump"; a same-type armor piece over
 *     an armor slot PURE-SWAPS (the slots are InventoryPlayer-backed in
 *     1.8.9); a swap with an empty hotbar slot is a pure two-way exchange;
 *     a non-empty digit slot with NO free inventory slot is a clean no-op.
 *   - GuiChat: ESC closes without sending; Enter sends the trimmed field
 *     as C01 when non-empty and closes; typed characters append to the
 *     field.
 *   - GuiContainer hover: a slot is hovered when the GUI-space cursor is in
 *     [pos-1, pos+17] of its 18x18 cell (isPointInRegion with 16x16).
 */
final class SimGame implements GamePort {

    // ------------------------------------------------------------- geometry

    /** Window client area on screen (matches the helper mock: 100,50,854,480). */
    static final int WIN_X = 100, WIN_Y = 50, WIN_W = 854, WIN_H = 480;
    /** The simulated OS virtual desktop: the REAL helper's SendInput layer
     * (hoverScreenAbsolute) refuses targets off it, so the fake exe models
     * the same refusal - garbage geometry must fail exactly like live. */
    static final int DESK_X = 0, DESK_Y = 0, DESK_W = 1920, DESK_H = 1080;
    /** GUI (scaled) resolution: 854x480 client pixels at GUI scale 2. */
    static final int GUI_W = 427, GUI_H = 240;

    /**
     * Whether the simulated player currently has an active potion effect.
     * Vanilla 1.8.9 GuiInventory extends InventoryEffectRenderer, whose
     * initGui re-anchors the WHOLE container while ANY effect is active:
     *
     *   this.guiLeft = 160 + (this.width - this.xSize - 200) / 2;
     *
     * (the effect list is drawn at guiLeft - 124, so the container shifts
     * RIGHT to make room). This is the live 4.2.0-14 hover-failure root
     * cause: the mod used to re-derive (width-176)/2 instead of reading the
     * live field, so with Strength II running every aim landed 60 GUI px
     * left of the real helmet slot - on the vanilla potion panel, where no
     * slot is ever hovered. The simulator models the shift INDEPENDENTLY of
     * the production code so the regression can catch a reintroduction.
     */
    boolean potionEffects = false;

    /** The container's real guiLeft (InventoryEffectRenderer arithmetic). */
    int guiLeft() {
        return potionEffects
                ? 160 + (GUI_W - 176 - 200) / 2
                : (GUI_W - 176) / 2;
    }

    /** The container's real guiTop (no vertical shift in vanilla 1.8.9). */
    int guiTop() {
        return (GUI_H - 166) / 2;
    }

    /** ContainerPlayer slot layout (GUI units, top-left of each cell). */
    static final int[] SLOT_X = new int[45];
    static final int[] SLOT_Y = new int[45];

    static {
        SLOT_X[0] = 144; SLOT_Y[0] = 36;                     // crafting result
        int[] gridX = {88, 106};                             // 2x2 craft grid 1-4
        for (int i = 0; i < 4; i++) {
            SLOT_X[1 + i] = gridX[i % 2];
            SLOT_Y[1 + i] = 26 + 18 * (i / 2);
        }
        for (int k = 0; k < 4; k++) {                        // armor 5-8 (helmet..boots)
            SLOT_X[5 + k] = 8;
            SLOT_Y[5 + k] = 8 + 18 * k;
        }
        for (int i = 0; i < 27; i++) {                       // main 9-35
            SLOT_X[9 + i] = 8 + 18 * (i % 9);
            SLOT_Y[9 + i] = 84 + 18 * (i / 9);
        }
        for (int i = 0; i < 9; i++) {                        // hotbar 36-44
            SLOT_X[36 + i] = 8 + 18 * i;
            SLOT_Y[36 + i] = 142;
        }
    }

    // ------------------------------------------------------------ test items

    /** Simple stack record (id/count/damage/maxDamage). */
    static final class Stack {
        final int id;
        final int count;
        int damage;
        final int maxDamage;

        Stack(int id, int count, int damage, int maxDamage) {
            this.id = id;
            this.count = count;
            this.damage = damage;
            this.maxDamage = maxDamage;
        }

        RepairBrain.ItemView view() {
            return new RepairBrain.ItemView(id, count, damage, maxDamage);
        }
    }

    // helmet id 1, chestplate 2, leggings 3, boots 4 (fake ids; armor slots
    // 5..8 accept exactly their own type), splash heal potion id 5,
    // EMPTY GLASS BOTTLE id 6 (what a drunk potion leaves in the hotbar -
    // a WATER bottle is a potion item (id 5) with damage 0 and is NEVER a
    // bottle - the drop op must never touch it), bow id 7, arrow id 8
    static final int HELMET = 1, CHEST = 2, LEGS = 3, BOOTS = 4, POTION = 5, BOTTLE = 6;
    static final int BOW = 7, ARROW = 8;
    static final int[] ARMOR_IDS = {HELMET, CHEST, LEGS, BOOTS};

    // ---------------------------------------------------------------- state

    final Stack[] slots = new Stack[45];     // window 0 container slots
    int currentItem = 0;                     // held hotbar index
    int screen = SCREEN_NONE;
    String chatField = "";
    volatile boolean playerAlive = true;
    /** v4.4.4: LWJGL's keyboard state for the modifier keys - the pump
     *  updates it on control-VK down/up messages, exactly what
     *  GuiScreen.isCtrlKeyDown() reads in the vanilla client. */
    boolean ctrlDown = false;
    int cursorX = 600, cursorY = 400;        // the player's cursor (screen coords)

    /**
     * v4.6.0: the LWJGL Mouse button states (0=left, 1=right, 2=middle) -
     * what Mouse.isButtonDown answers. The helper's MBTN (SendInput button
     * events) drive these through {@link #mouseButtonEvent(int, boolean)};
     * the player's own physical clicks would arrive through the same path.
     */
    final boolean[] mouseButtons = new boolean[8];
    /** The vanilla in-game use-item state (a charging bow). The armor
     *  right-click equip is instant - it never enters this state. */
    boolean usingItem;
    long useStartNanos;
    /** v4.6.0 fault knobs for the wear-back's crosshair read (the
     *  production read is GamePort.crosshairSafeForUse). */
    boolean crosshairHitsEntity = false;
    boolean crosshairHitsChest = false;
    /** v4.6.0 fault: the server drops the wear-back's use packet - the
     *  right-click never equips (the flow must retry once, then fall back
     *  to the verified inventory swap). */
    boolean blockRightClickEquip = false;

    // keybinds (LWJGL keycodes - defaults: E=18 inventory, T=20 chat, TAB=15 macro, 1..9 = 2..10)
    final int[] hotbarKeys = {2, 3, 4, 5, 6, 7, 8, 9, 10};
    int inventoryKey = 18;
    int chatKey = 20;
    /** v4.2.0: the repair MACRO keybind (the handler's client-tick drain). */
    int macroKey = 15;
    /** v4.3.0: the drop keybind (default Q = LWJGL 16, one item per press). */
    int dropKey = 16;

    /** The command the simulated handler sends on a macro press (the
     *  handler reads cfg.command - the same string every test uses). */
    String macroCommand = "/repair hand";
    /** Fault: the press reaches the keybind but the send never happens
     *  (rebound key, another mod consuming the event, focus oddity) - the
     *  flow's MacroSend verification must catch it and the v4.2.1
     *  direct-mirror fallback must carry the flow (exactly one C01). */
    boolean swallowMacroPress = false;
    /** v4.2.1 fault: the posted macro key press never reaches the keybind
     *  AT ALL - the live 4.2.0-17 Windows run (15/15 flows): every exe
     *  input that a GUI consumes lands (E, digits), every no-screen
     *  keybind tick the flow needs after that lands (the armor-held
     *  select), but the macro TAB press is eaten between PostMessage and
     *  KeyBinding.onTick (OptiFine/5zig/mkb patch that surface). The flow
     *  must recover through the direct-mirror fallback. */
    boolean eatMacroKeyEvents = false;
    /** v4.2.1 fault: the direct-mirror fallback is refused too (screen
     *  open / client thread dead) - the flow must abort cleanly with the
     *  stage diagnostics and NOTHING may reach the server. */
    boolean refuseDirectSend = false;
    /**
     * v4.4.1 fault: the repair macro key is bound to a MOUSE button - the
     * helper cannot press it ({@code macroKeyVk()} answers -1, exactly like
     * the live port for a mouse binding). The flow must send the command
     * through the direct-mirror path instead of watching a repair only the
     * player could make.
     */
    boolean macroKeyMouseBound = false;
    /** Fault: the handler sends a DIFFERENT command than the flow expects
     *  (a mid-flow config reload) - the exact-string verification must
     *  refuse to confirm it. The wrong command still reaches the server
     *  (a sent packet cannot be unsent); the flow aborts unconfirmed. */
    String macroSendOverride = null;

    /**
     * KeyBinding press counters, indexed by LWJGL keycode: runTick's event
     * loop increments them per DOWN event (KeyBinding.onTick) and the
     * post-batch isPressed() polling consumes them ({@link
     * #applyDeferredKeybinds()}).
     */
    private final int[] keybindTicks = new int[256];

    // --------------------------------------------------------------- server

    /** What the fake server does with "/repair hand". */
    enum ServerMode { REPAIR_HELD, PERMISSION_DENIED, REFUSE, SILENT }

    volatile ServerMode serverMode = ServerMode.REPAIR_HELD;
    volatile long serverDelayMs = 40;
    /** Test-only fault hook: runs when a key press opens the inventory. */
    Runnable onInventoryOpen;
    /** v4.3.0 test hook: runs after every C09 held-item change (the exe
     *  flow's hold digit, the digit selects in the watch/wear-back, the
     *  restore). Used to inject the player's macro repair at the exact
     *  moment the piece becomes the held item. */
    Runnable onHeldChange;

    /** Fault hook: slotGuiPoint answers with the old (width-176)/2 centering
     *  instead of the live guiLeft - the deliberate wrong-transform case. */
    boolean legacyCentering = false;

    /** Command lines that actually reached the server (C01 payloads). */
    final List<String> serverReceived = new ArrayList<String>();
    /** Everything that happened, for the assertions ("C16 open", "swap ...", ...). */
    final List<String> events = new ArrayList<String>();
    /**
     * Every digit key pressed while the inventory screen was open:
     * {vk, hoveredContainerSlot, hotbarIndex} - the click-safety assertions
     * run over this (a digit may only ever be pressed over the target slot).
     */
    final List<int[]> digitPressesInInventory = new ArrayList<int[]>();

    private final ScheduledExecutorService server =
            Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "SimGame-Server");
                    t.setDaemon(true);
                    return t;
                }
            });

    // ------------------------------------------------------- input handling

    /**
     * One LWJGL Keyboard event as delivered by {@link WinPump} after the OS
     * message queue was pumped - the vanilla 1.8.9 routing, transcribed
     * from the decompiled sources:
     *
     * - a screen open at FRAME start drains the batch itself
     *   (GuiScreen.handleInput -> handleKeyboardInput): keyTyped(char,
     *   keyCode) runs on DOWN events only, UP events are swallowed, and a
     *   screen that closed mid-batch still eats the rest of the batch
     *   (the handleInput loop runs on the old GuiScreen object).
     * - no screen at frame start: runTick's event loop -
     *   KeyBinding.onTick(keycode) per DOWN event - and every keybind
     *   ACTION happens only after the whole batch via isPressed() polling
     *   ({@link #applyDeferredKeybinds()}).
     *
     * @param keycode the LWJGL keycode (0 for a standalone char event)
     * @param down   the event state (true = key down)
     * @param chr    the event character (0 for a bare key event, the merged
     *               synthesized char for a combined one)
     * @param screenOpenAtFrameStart whether a screen was open when the
     *               frame began (Minecraft.runTick's routing decision)
     */
    void lwjglEvent(int keycode, boolean down, int chr,
                    boolean screenOpenAtFrameStart) {
        if (screenOpenAtFrameStart) {
            if (!down) {
                return;   // handleKeyboardInput: keyTyped only on DOWN
            }
            if (screen == SCREEN_INVENTORY) {
                keyTypedInventory(keycode);
            } else if (screen == SCREEN_CHAT) {
                keyTypedChat(chr, keycode);
            }
            // SCREEN_OTHER: no other screen is ever opened in this model;
            // a screen that closed mid-batch keeps swallowing (vanilla
            // keeps draining the old GuiScreen's handleInput loop)
            return;
        }
        if (down && keycode > 0 && keycode < 256) {
            if (eatMacroKeyEvents && keycode == macroKey) {
                return;   // fault: the posted macro key never ticks the keybind
            }
            keybindTicks[keycode]++;   // KeyBinding.onTick(keycode)
        }
    }

    /**
     * Minecraft.runTick's post-batch keybind polling - runs only when the
     * frame began with no screen open. isPressed() CONSUMES the ticks, so
     * a key pressed twice inside one batch still acts once. The chat opens
     * here (keyBindChat.isPressed()), the inventory opens here (C16 +
     * GuiInventory), and the digit keybinds switch the held slot
     * (EntityPlayerSP syncs it as C09).
     */
    void applyDeferredKeybinds() {
        if (keybindTicks[chatKey] > 0) {
            keybindTicks[chatKey] = 0;
            screen = SCREEN_CHAT;
            chatField = "";
            events.add("open chat (GuiChat)");
        }
        if (keybindTicks[inventoryKey] > 0) {
            keybindTicks[inventoryKey] = 0;
            screen = SCREEN_INVENTORY;
            events.add("C16 OPEN_INVENTORY + GuiInventory");
            if (onInventoryOpen != null) onInventoryOpen.run();
        }
        for (int i = 0; i < 9; i++) {
            if (keybindTicks[hotbarKeys[i]] > 0) {
                keybindTicks[hotbarKeys[i]] = 0;
                currentItem = i;
                events.add("C09 held " + i);
                if (onHeldChange != null) onHeldChange.run();
            }
        }
        // ---- v4.3.0: the drop key (vanilla runTick: while
        // keyBindDrop.isPressed() thePlayer.dropOneItem(isCtrlKeyDown()) -
        // in-game only, one item per press, whole stack with Ctrl)
        if (keybindTicks[dropKey] > 0) {
            keybindTicks[dropKey] = 0;
            Stack held = slots[36 + currentItem];
            if (held != null) {
                if (ctrlDown) {
                    // vanilla Ctrl+Q: dropOneItem(true) - the WHOLE held
                    // stack in one press (C07 DROP_ALL_ITEMS)
                    slots[36 + currentItem] = null;
                    events.add("C07 DROP_ALL_ITEMS (slot " + (36 + currentItem)
                            + ", whole stack of " + held.count + ")");
                } else {
                    // vanilla Q: ONE item leaves the held stack (a new Stack object -
                    // Stack.count is final, the sim replaces the stack like the
                    // server's WindowItems sync would)
                    slots[36 + currentItem] = held.count > 1
                            ? new Stack(held.id, held.count - 1, held.damage, held.maxDamage)
                            : null;
                    events.add("C07 DROP_ITEM (slot " + (36 + currentItem) + ", one item)");
                }
            }
        }
        // ---- v4.2.0: the handler's macro drain (RepairMacro.consumeAndSend,
        // a Forge ClientTickEvent END after runTick) - the mirror of the
        // chat-Enter send path, recorded for the flow's MacroSend check.
        // v4.2.1: the drain counts the ticked press (RepairMacro semantics)
        // and while the direct-mirror fallback's suppression window is open
        // it only CONSUMES presses - a late keybind tick after the fallback
        // sent must not double-send the C01.
        if (keybindTicks[macroKey] > 0) {
            keybindTicks[macroKey] = 0;   // the drain: one send per burst
            MacroSend.notePressTicked();
            if (MacroSend.isPressSendSuppressed()) {
                return;   // consume only: the fallback just sent this command
            }
            if (swallowMacroPress) {
                return;   // fault: the press ticked but the send never happened
            }
            String cmd = macroSendOverride != null ? macroSendOverride : macroCommand;
            events.add("MACRO send \"" + cmd + "\"");
            // GuiScreen.sendChatMessage(msg, true) mirror: history + C01
            events.add("C01 ChatMessage \"" + cmd + "\"");
            serverReceived.add(cmd);
            MacroSend.record(cmd);
            serverHandle(cmd);
        }
    }

    /**
     * v4.2.1: the GamePort.directSendCommand implementation for the sim -
     * the same client-thread discipline the McPort production version
     * applies: re-check arrivedAfter first (the drain may have sent in the
     * meantime), then drain any already-ticked presses, then open the
     * suppression window, then the exact chat-Enter mirror + record.
     */
    public boolean directSendCommand(String command, long fromMs) {
        if (refuseDirectSend) {
            return false;   // fault: the fallback is refused too
        }
        if (MacroSend.arrivedAfter(fromMs, command)) {
            return true;   // the drain sent it in the meantime
        }
        if (!playerAlive || screen != SCREEN_NONE) {
            MacroSend.notePressSwallowed(screen == SCREEN_NONE ? null : String.valueOf(screen));
            return false;   // the same gate the drain applies
        }
        keybindTicks[macroKey] = 0;   // drain late-ticked presses
        MacroSend.noteDirectSend();
        events.add("C01 ChatMessage \"" + command + "\" (direct-mirror fallback)");
        serverReceived.add(command);
        MacroSend.record(command, "direct-mirror");
        serverHandle(command);
        return true;
    }

    /**
     * GuiContainer.keyTyped: ESC or the inventory key close through
     * EntityPlayerSP.closeScreen (C0D CloseWindow); digits go to
     * checkHotbarKeys, which matches the KEYBIND KEYCODE - the event's own
     * character is irrelevant for the swap.
     */
    private void keyTypedInventory(int keycode) {
        if (keycode == 1 || keycode == inventoryKey) {   // ESC or the inventory key
            screen = SCREEN_NONE;
            events.add("C0D CloseWindow(0)");
            return;
        }
        int digit = hotbarDigit(keycode);
        if (digit >= 0) {
            int hovered = hoveredContainerSlot();
            digitPressesInInventory.add(new int[]{WinKeys.map(keycode), hovered, digit});
            // GuiContainer.checkHotbarKeys: needs a hovered slot and
            // nothing held on the cursor (the sim never holds one)
            if (hovered >= 0) {
                events.add("C0E click window=0 slot=" + hovered
                        + " button=" + digit + " mode=2 (swap)");
                swapMode2(hovered, digit);
            } else {
                events.add("digit " + (digit + 1) + " over NO slot - vanilla no-op");
            }
        }
    }

    /**
     * GuiChat.keyTyped + GuiTextField.textboxKeyTyped: ESC closes without
     * sending; Enter (28) / numpad Enter (156) sends the trimmed field as
     * C01 when non-empty and closes; every other event types its character
     * when ChatAllowedCharacters accepts it. The character rides the event
     * itself - a combined key event (a WM_KEYDOWN whose synthesized WM_CHAR
     * merged into it) types through the same default case, which is exactly
     * why the helper types with WM_CHAR ONLY (see WinPump: the rejected
     * keyed-char design doubles every character through these two paths).
     */
    private void keyTypedChat(int chr, int keycode) {
        if (keycode == 1) {   // ESC
            screen = SCREEN_NONE;
            chatField = "";
            events.add("close chat (Esc, nothing sent)");
            return;
        }
        if (keycode == 28 || keycode == 156) {   // Enter / numpad Enter
            String line = chatField.trim();
            screen = SCREEN_NONE;
            chatField = "";
            if (!line.isEmpty()) {
                events.add("C01 ChatMessage \"" + line + "\"");
                serverReceived.add(line);
                serverHandle(line);
            }
            return;
        }
        // GuiTextField.textboxKeyTyped: the cursor-moving control keys
        // (home/left/right/end/delete) are cursor-model no-ops here;
        // backspace deletes the last character; the default case filters
        // through ChatAllowedCharacters (char >= 32, != 127, != 167)
        if (keycode == 14) {   // backspace
            if (!chatField.isEmpty()) {
                chatField = chatField.substring(0, chatField.length() - 1);
            }
        } else if (keycode != 199 && keycode != 203 && keycode != 205
                && keycode != 207 && keycode != 211) {
            if (chr != 167 && chr >= 32 && chr != 127) {
                chatField += (char) chr;
            }
        }
    }

    /**
     * v4.3.0 test helper: run an arbitrary server-side action after a delay
     * (used for the deterministic "the player wore the piece back" hook).
     */
    void schedule(long delayMs, Runnable r) {
        server.schedule(r, delayMs, TimeUnit.MILLISECONDS);
    }

    /**
     * v4.3.0 test helper: run the server's "/repair hand" handling after a
     * delay - the faithful model of "the player pressed their macro key and
     * the server repaired the held item" (the C01 itself is not claimed by
     * this helper; it goes through the macro drain in the scenarios that
     * test the key press itself).
     */
    void scheduleServerRepair(long delayMs) {
        server.schedule(new Runnable() {
            public void run() {
                serverHandle("/repair hand");
            }
        }, delayMs, TimeUnit.MILLISECONDS);
    }

    /** The fake server handles one received command line. */
    private void serverHandle(final String line) {
        final ServerMode mode = serverMode;
        final long delay = serverDelayMs;
        server.schedule(new Runnable() {
            public void run() {
                if (!"/repair hand".equals(line)) {
                    pushChat("Unknown command. Type /help for help.");
                    return;
                }
                if (mode == ServerMode.SILENT) return;   // the timeout test
                if (mode == ServerMode.PERMISSION_DENIED) {
                    pushChat("I'm sorry, but you do not have permission to execute this command."
                            + " Please contact the server administrators if you believe that"
                            + " this is in error.");
                    return;
                }
                if (mode == ServerMode.REFUSE) {
                    pushChat("You cannot afford to repair this item.");
                    return;
                }
                // REPAIR_HELD: repair the held item, sync the inventory, reply
                Stack held = slots[36 + currentItem];
                if (held == null || held.maxDamage <= 0) {
                    pushChat("You must be holding a repairable item.");
                    return;
                }
                held.damage = 0;   // S2F WindowItems durability sync
                events.add("SERVER repaired held (slot " + (36 + currentItem) + ")");
                pushChat("Your item in hand has been repaired.");
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    /** The server pushes a chat line - arrives like the Handler's chat event. */
    private void pushChat(String line) {
        events.add("SERVER chat: \"" + line + "\"");
        NativeFlow.REPLY_QUEUE.add(line);
    }

    // ------------------------------------------------- mouse button input

    /**
     * One SendInput mouse button event as delivered by {@link WinPump} (the
     * helper's MBTN). Mouse buttons do NOT ride the keyboard message queue:
     * the OS delivers them to the window under the cursor and LWJGL's
     * WindowsDisplay mouse handling updates the Mouse state + event buffer,
     * which vanilla runTick polls IN-GAME. With a screen open the click
     * lands in the GUI - the guarded screens absorb it (the flow never
     * clicks inside a screen; the wear-back and the bow draw only ever run
     * with no screen up).
     *
     * <p>In-game this is the vanilla rightClickMouse / release-use path,
     * transcribed from the 1.8.9 mechanics:</p>
     * <ul>
     *   <li>right DOWN edge -> useItem(): armor in hand equips onto the
     *       body (vanilla ItemArmor.onItemRightClick through the
     *       sendUseItem fallback - onto an EMPTY armor slot only; a piece
     *       already worn is NOT swapped because the same-id materials
     *       compare equal), a bow starts charging, anything else is a
     *       no-op;</li>
     *   <li>right UP edge -> stopUsingItem(): a charging bow FIRES (the
     *       charge is the ms between the edges - the exact timing the
     *       helper orchestrates); the instant armor equip is unaffected.</li>
     * </ul>
     */
    void mouseButtonEvent(int button, boolean down) {
        if (button < 0 || button >= mouseButtons.length) return;
        boolean edge = mouseButtons[button] != down;
        mouseButtons[button] = down;
        if (!edge) return;   // the OS drops a repeated down/up for this button
        events.add("MOUSEBTN " + button + (down ? " down" : " up"));
        if (screen != SCREEN_NONE) {
            events.add("  click swallowed by the open screen");
            return;
        }
        if (!playerAlive) return;
        if (button == 1) {   // the use button
            if (down) {
                useHeldItem();
            } else {
                stopUsingHeldItem();
            }
        }
    }

    /** The vanilla rightClickMouse use model (in-game, right button down). */
    private void useHeldItem() {
        Stack held = slots[36 + currentItem];
        if (held == null) {
            events.add("USE_ITEM no-op (empty hand)");
            return;
        }
        for (int a = 0; a < ARMOR_IDS.length; a++) {
            if (held.id == ARMOR_IDS[a]) {
                if (slots[5 + a] == null) {
                    if (blockRightClickEquip) {
                        events.add("USE_ITEM equip DROPPED (fault: the server "
                                + "ignored the use)");
                        return;
                    }
                    slots[5 + a] = held;
                    slots[36 + currentItem] = null;   // the hand empties
                    events.add("USE_ITEM equip armor " + held.id + " (right-click)");
                } else {
                    // vanilla 1.8.9: the same-id materials compare equal,
                    // so nothing is equipped - the click is a clean no-op
                    events.add("USE_ITEM refused (armor slot occupied)");
                }
                return;
            }
        }
        if (held.id == BOW) {
            usingItem = true;
            useStartNanos = System.nanoTime();
            events.add("USE_ITEM start bow charge");
            return;
        }
        events.add("USE_ITEM no-op");
    }

    /** The vanilla release-use path (right button up while using). */
    private void stopUsingHeldItem() {
        if (!usingItem) return;
        usingItem = false;
        long chargeMs = (System.nanoTime() - useStartNanos) / 1000000L;
        Stack held = slots[36 + currentItem];
        if (held != null && held.id == BOW) {
            events.add("ARROW fired chargeMs=" + chargeMs);
        }
    }

    /** Any arrow anywhere in the inventory (the bow helper's ammo check). */
    boolean hasArrows() {
        for (int i = 0; i < 45; i++) {
            if (slots[i] != null && slots[i].id == ARROW) return true;
        }
        return false;
    }

    /** Test body for the bow helper: the bow held, arrows in the hotbar. */
    void bowBody() {
        standardBody();
        slots[36] = new Stack(BOW, 1, 0, 400);    // the bow held in slot 1
        slots[40] = new Stack(ARROW, 64, 0, 0);   // arrows in hotbar slot 5
        events.clear();
    }

    /** The current charge of a held bow in ms (-1 when not charging). */
    long bowChargeMs() {
        return usingItem ? (System.nanoTime() - useStartNanos) / 1000000L : -1L;
    }

    // ---------------------------------------------- vanilla container logic
    /**
     * Container.slotClick mode 2, transcribed 1:1 from the decompiled 1.8.9
     * source: the clicked stack is COPIED to the hotbar slot first; the
     * displaced hotbar item goes INTO the clicked slot only when
     * `slot.inventory == inventoryplayer && slot.isItemValid(item)` (the
     * decompiled `flag`). v4.3.1 CORRECTION: ContainerPlayer builds the four
     * armor slots as `new Slot(inventoryplayer, ...)` with an isItemValid
     * override - they ARE InventoryPlayer-backed, so the flag shortcut
     * applies to them: a same-type armor piece in the digit slot PURE-SWAPS
     * with the armor slot; any other stack (and anything over the crafting
     * slots, which are craftMatrix-backed) is RELOCATED through
     * addItemStackToInventory - getFirstEmptyStack, hotbar scanned first
     * (the "sword jump"). A swap with an empty hotbar slot is a pure two-way
     * exchange; with a non-empty digit slot and NO free inventory slot the
     * click is a clean NO-OP (nothing moves anywhere).
     */
    private void swapMode2(int slotId, int hotbarIdx) {
        Stack hotbar = slots[36 + hotbarIdx];      // itemstack7 = hotbar item
        Stack clicked = slots[slotId];             // itemstack11 = slot content
        // vanilla flag: hotbar == null || (slot.inventory == inventoryplayer
        // && slot.isItemValid(hotbar)) - slots 5-44 (armor + main + hotbar)
        // are InventoryPlayer-backed in window 0; crafting slots 0-4 are not
        boolean slotPlayerOwned = slotId >= 5;
        boolean hotbarValidForSlot = slotPlayerOwned && isValidForSlot(slotId, hotbar);
        boolean flag = hotbar == null || hotbarValidForSlot;
        int firstEmptyMain = -1;              // mainInventory index, 0-8 = hotbar
        if (!flag) {
            firstEmptyMain = firstEmptyStack();
            flag |= firstEmptyMain > -1;
        }
        if (clicked != null && flag) {
            slots[36 + hotbarIdx] = clicked;      // clicked stack -> hotbar (vanilla copies)
            if (!(hotbarValidForSlot || hotbar == null)) {
                if (firstEmptyMain > -1) {
                    slots[toContainerSlot(firstEmptyMain)] = hotbar;   // relocated
                    slots[slotId] = null;
                    events.add("  displaced hotbar item relocated to container slot "
                            + toContainerSlot(firstEmptyMain) + " (the sword jump)");
                }
            } else {
                slots[slotId] = hotbar;           // plain two-way exchange
            }
        } else if (clicked == null && hotbar != null && isValidForSlot(slotId, hotbar)) {
            slots[slotId] = hotbar;               // hotbar -> empty slot (the re-equip)
            slots[36 + hotbarIdx] = null;
        } else if (clicked != null && !flag) {
            events.add("  swap REFUSED (displaced item cannot enter slot, no empty slot)");
        }
    }

    /** Armor slots only accept their own piece; everything else accepts all. */
    private static boolean isValidForSlot(int slotId, Stack stack) {
        if (slotId < 5 || slotId > 8) return true;
        return stack != null && stack.id == ARMOR_IDS[slotId - 5];
    }

    /** InventoryPlayer.getFirstEmptyStack: mainInventory 0-35, hotbar first. */
    private int firstEmptyStack() {
        for (int m = 0; m < 36; m++) {
            if (slots[toContainerSlot(m)] == null) return m;
        }
        return -1;
    }

    /** mainInventory index (0-8 hotbar, 9-35 main) -> container slot id. */
    private static int toContainerSlot(int mainIndex) {
        return mainIndex < 9 ? 36 + mainIndex : mainIndex;
    }

    /** The hotbar index a keycode selects, or -1. */
    private int hotbarDigit(int lwjgl) {
        for (int i = 0; i < 9; i++) {
            if (hotbarKeys[i] == lwjgl) return i;
        }
        return -1;
    }

    // -------------------------------------------------------------- GamePort

    @Override
    public boolean playerActive() {
        return playerAlive;
    }

    @Override
    public int screenKind() {
        return screen;
    }

    @Override
    public String screenName() {
        switch (screen) {
            case SCREEN_NONE: return "none";
            case SCREEN_INVENTORY: return "GuiInventory";
            case SCREEN_CHAT: return "GuiChat";
            default: return "Other";
        }
    }

    @Override
    public int heldSlot() {
        return currentItem;
    }

    @Override
    public RepairBrain.ItemView hotbarView(int hotbarIndex) {
        Stack s = slots[36 + hotbarIndex];
        return s == null ? new RepairBrain.ItemView(-1, 0, 0, 0) : s.view();
    }

    @Override
    public RepairBrain.ItemView armorView(int armorIndex) {
        Stack s = slots[5 + armorIndex];          // 0=helmet..3=boots
        return s == null ? new RepairBrain.ItemView(-1, 0, 0, 0) : s.view();
    }

    /**
     * GuiContainer.drawScreen's hover computation: the GUI-space cursor must
     * be in [pos-1, pos+17] of the 18x18 cell (isPointInRegion, 16x16).
     */
    @Override
    public int hoveredContainerSlot() {
        if (screen != SCREEN_INVENTORY) return -1;
        int gx = (cursorX - WIN_X) * GUI_W / WIN_W;
        int gy = (cursorY - WIN_Y) * GUI_H / WIN_H;
        for (int slot = 0; slot < 45; slot++) {
            int x = guiLeft() + SLOT_X[slot];
            int y = guiTop() + SLOT_Y[slot];
            if (gx >= x - 1 && gx <= x + 17 && gy >= y - 1 && gy <= y + 17) {
                return slot;
            }
        }
        return -1;
    }

    @Override
    public int[] slotGuiPoint(int containerSlot) {
        if (screen != SCREEN_INVENTORY) return null;
        if (legacyCentering) {
            // fault hook for the regression test: answer with the OLD
            // pre-fix arithmetic that re-derives the origin instead of
            // reading the live container fields - with a potion effect
            // active this is exactly the live 4.2.0-14 bug
            return new int[]{
                    (GUI_W - 176) / 2 + SLOT_X[containerSlot] + 8,
                    (GUI_H - 166) / 2 + SLOT_Y[containerSlot] + 8,
                    GUI_W, GUI_H};
        }
        return new int[]{
                guiLeft() + SLOT_X[containerSlot] + 8,
                guiTop() + SLOT_Y[containerSlot] + 8,
                GUI_W, GUI_H};
    }

    /** The sim-side coordinate snapshot (same keys as McPort's). */
    @Override
    public String[] coordDiagnostics(int containerSlot) {
        if (screen != SCREEN_INVENTORY) return null;
        int mx = cursorX - WIN_X;
        int my = WIN_H - (cursorY - WIN_Y); // LWJGL Y is bottom-up
        return new String[]{
                "mc=1.8.9-sim",
                "screen=GuiInventory(sim)",
                "windowId=0",
                "slot=" + containerSlot,
                "expected=" + (slots[containerSlot] == null ? "empty"
                        : slots[containerSlot].id),
                "guiScale=2",
                "guiW=" + GUI_W + " guiH=" + GUI_H,
                "scaledW=" + GUI_W + " scaledH=" + GUI_H,
                "displayW=" + WIN_W + " displayH=" + WIN_H,
                "mouseX=" + mx + " mouseYBottomUp=" + my,
                "guiLeft=" + guiLeft() + " guiTop=" + guiTop(),
                "slotPoint=" + (guiLeft() + SLOT_X[containerSlot] + 8)
                        + "," + (guiTop() + SLOT_Y[containerSlot] + 8)};
    }

    /** The current chat field text (null when no chat is open) - kept for
     *  the pump-semantics assertions (the flow itself never opens a chat
     *  since v4.2.0: the macro key press sends the command). */
    public String chatFieldText() {
        return screen == SCREEN_CHAT ? chatField : null;
    }

    @Override
    public int hotbarKeyVk(int slot) {
        return WinKeys.map(hotbarKeys[slot]);
    }

    @Override
    public int hotbarKeyLwjgl(int slot) {
        return hotbarKeys[slot];
    }

    @Override
    public int inventoryKeyVk() {
        return WinKeys.map(inventoryKey);
    }

    @Override
    public int inventoryKeyLwjgl() {
        return inventoryKey;
    }

    @Override
    public int dropKeyVk() {
        return WinKeys.map(dropKey);
    }

    @Override
    public int macroKeyVk() {
        return macroKeyMouseBound ? -1 : WinKeys.map(macroKey);
    }

    @Override
    public int healPotionHotbarSlot() {
        for (int i = 0; i < 9; i++) {
            Stack s = slots[36 + i];
            if (s != null && s.id == POTION) return i;
        }
        return -1;
    }

    @Override
    public boolean emergencyCloseScreen() {
        if (screen == SCREEN_NONE) return true;
        events.add("EMERGENCY mod-side close of " + screenName());
        screen = SCREEN_NONE;
        chatField = "";
        return true;
    }

    /**
     * v4.6.0: the crosshair safety read the wear-back's right-click equip
     * checks before sending the use action. The sim models the two unsafe
     * cases through fault knobs (an entity in reach / an activatable block
     * like a chest in reach); the default crosshair is safe.
     */
    @Override
    public boolean crosshairSafeForUse() {
        return !crosshairHitsEntity && !crosshairHitsChest;
    }

    // ------------------------------------------------------------- helpers

    /** Standard test body: full armor (mixed damage), sword, potion, junk. */
    void standardBody() {
        for (int i = 0; i < 45; i++) slots[i] = null;
        slots[5] = new Stack(HELMET, 1, 200, 300);      // helmet 33% left (most damaged)
        slots[6] = new Stack(CHEST, 1, 100, 500);
        slots[7] = new Stack(LEGS, 1, 50, 450);
        slots[8] = new Stack(BOOTS, 1, 0, 400);         // boots fully repaired
        slots[36] = new Stack(99, 1, 0, 1000);          // sword in hotbar 0 (held)
        slots[37] = new Stack(POTION, 1, 0, 0);         // splash heal potion in hotbar 1
        for (int i = 2; i < 8; i++) slots[36 + i] = new Stack(50 + i, 3, 0, 0);   // junk
        slots[44] = null;                               // ONE empty hotbar slot (index 8)
        for (int i = 9; i < 18; i++) slots[i] = new Stack(200 + i, 1, 0, 0);      // main items
        currentItem = 0;
        screen = SCREEN_NONE;
        chatField = "";
        playerAlive = true;
        cursorX = 600;
        cursorY = 400;
        potionEffects = false;
        legacyCentering = false;
        usingItem = false;
        useStartNanos = 0;
        crosshairHitsEntity = false;
        crosshairHitsChest = false;
        blockRightClickEquip = false;
        for (int b = 0; b < mouseButtons.length; b++) mouseButtons[b] = false;
        serverMode = ServerMode.REPAIR_HELD;
        serverDelayMs = 40;
        serverReceived.clear();
        events.clear();
        digitPressesInInventory.clear();
        NativeFlow.REPLY_QUEUE.clear();
    }

    /** Full slot dump for the "nothing else moved" assertions. */
    String dump() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 45; i++) {
            Stack s = slots[i];
            sb.append(i).append(':');
            sb.append(s == null ? "-" : s.id + "/" + s.damage).append(' ');
        }
        sb.append("held=").append(currentItem).append(" screen=").append(screenName());
        return sb.toString();
    }

    void shutdown() {
        server.shutdownNow();
    }
}
