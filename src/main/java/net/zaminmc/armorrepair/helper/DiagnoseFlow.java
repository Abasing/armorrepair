package net.zaminmc.armorrepair.helper;

import java.util.ArrayList;
import java.util.List;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * /armorrepair diagnose (v4.3.0) - the SAFE cursor-only diagnostic flow.
 * Runs the exact coordinate pipeline the repair flow uses (same
 * {@link NativeFlow#computeHoverTarget}, same verified-hover primitive)
 * against the helmet slot (container slot 5) and REPORTS everything -
 * without ever pressing a digit, swapping an item or sending a command.
 *
 * Sequence (per the live-validation spec):
 *   1. verify a player is present
 *   2. save the current cursor position (MSAVE)
 *   3. open the vanilla inventory with the REAL key press through the exe
 *   4. identify the helmet slot (container slot 5)
 *   5. compute its screen target through the corrected pipeline
 *   6. move the real Windows cursor there (SendInput + readback)
 *   7. read back the actual Windows cursor position (helper reply)
 *   8. read the actual Minecraft/LWJGL mouse position
 *   9. read GuiContainer.theSlot
 *  10. report the full geometry + the verdict
 *  11. restore the original cursor position (MREST)
 *  12. close the inventory safely (real key press)
 *
 * The class has NO digit-press code path at all: the only keys it sends
 * are the inventory key (open + close). The guard/cleanup discipline is
 * the flow engine's own: InputGuard.begin/end in a finally-equivalent
 * path, cursor restore + screen close on every exit, cancellation checked
 * between steps, and a helper death mid-flow aborts with the screen
 * closed mod-side (the documented emergency path).
 *
 * The verdict distinguishes exactly the failure layers that matter:
 *   - the helper moved the cursor somewhere else than requested
 *     (the helper's own post-move readback refuses: ERR MOVE)
 *   - Windows reports the requested point but LWJGL sees different
 *     client coordinates (layer mismatch in the log)
 *   - LWJGL sees the right position but GuiContainer.theSlot names a
 *     different slot (layout/hover-region disagreement)
 *   - the hover did not settle in time
 */
public final class DiagnoseFlow implements Runnable {

    private static final Logger LOG = LogManager.getLogger("ArmorRepair");

    /** Same budget the repair flow gives one aim + verify window. */
    private static final long HOVER_VERIFY_MS = 600;
    private static final long SCREEN_WAIT_MS = 1200;
    private static final long POLL_MS = 5;

    public interface Listener {
        /** Called exactly once when the diagnose ends (executor thread). */
        void onDiagnoseFinished(boolean pass, List<String> summary);
    }

    private final GamePort port;
    private final HelperLink link;
    private final int containerSlot;   // 5 = helmet
    private final String pieceName;
    private final boolean guard;
    private final Listener listener;
    private final AtomicBooleanLite cancelled = new AtomicBooleanLite();

    public DiagnoseFlow(int containerSlot, String pieceName, Listener listener) {
        this(McPort.INSTANCE, BridgeLink.INSTANCE, containerSlot, pieceName, listener, true);
    }

    /** Full constructor - the headless test injects its simulator here. */
    DiagnoseFlow(GamePort port, HelperLink link, int containerSlot, String pieceName,
                 Listener listener, boolean guard) {
        this.port = port;
        this.link = link;
        this.containerSlot = containerSlot;
        this.pieceName = pieceName;
        this.listener = listener;
        this.guard = guard;
    }

    public void cancel() {
        cancelled.set(true);
    }

    @Override
    public void run() {
        List<String> summary = new ArrayList<String>();
        boolean pass = false;
        try {
            pass = execute(summary);
        } catch (DiagnoseAbort a) {
            summary.add("ABORTED: " + a.getMessage());
        } catch (NativeFlow.Abort a) {
            summary.add("ABORTED: " + a.getMessage());
        } catch (HelperLink.Failure f) {
            summary.add("ABORTED: helper link failure - " + f.getMessage());
        } catch (Throwable t) {
            summary.add("ABORTED: internal error - " + t);
        }
        // cleanup on EVERY exit path: guard down, cursor back, screen closed
        InputGuard.end();
        try {
            link.restoreCursor();
        } catch (Throwable ignored) {
        }
        try {
            closeScreenQuietly();
        } catch (Throwable ignored) {
        }
        LOG.info("[AR-DIAG] diagnose finished: " + (pass ? "PASS" : "FAIL"));
        for (String line : summary) {
            LOG.info("[AR-DIAG] " + line);
        }
        if (listener != null) listener.onDiagnoseFinished(pass, summary);
    }

    private boolean execute(List<String> summary)
            throws DiagnoseAbort, HelperLink.Failure, NativeFlow.Abort {
        if (!port.playerActive()) {
            throw new DiagnoseAbort("player inactive (death/disconnect/world change)");
        }
        String err = link.ensureAlive();
        if (err != null) throw new DiagnoseAbort("helper unavailable: " + err);

        // ---- save the cursor, guard input, open the inventory for real
        if (guard) InputGuard.begin();
        link.saveCursor();
        diag("saved the player's cursor, opening the inventory");

        final int invVk = port.inventoryKeyVk();
        if (invVk < 0) {
            throw new DiagnoseAbort("the inventory key is bound to a mouse button or"
                    + " unmappable - rebind it to a keyboard key (Options > Controls)");
        }
        link.key(invVk);
        long deadline = System.currentTimeMillis() + SCREEN_WAIT_MS;
        while (port.screenKind() != GamePort.SCREEN_INVENTORY) {
            checkCancelled();
            if (!port.playerActive()) throw new DiagnoseAbort("player inactive mid-diagnose");
            if (System.currentTimeMillis() > deadline) {
                throw new DiagnoseAbort("the inventory screen did not open (screen: "
                        + port.screenName() + ")");
            }
            sleep(POLL_MS);
        }
        diag("inventory open: " + port.screenName());

        // ---- the Minecraft-side coordinate snapshot BEFORE aiming
        diagChain(port.coordDiagnostics(containerSlot));

        // ---- aim through the SAME pipeline the repair flow uses
        int[] rect = link.winRect();
        if (rect[4] == 1) throw new DiagnoseAbort("the Minecraft window is minimized");
        diag("winRect=" + rect[0] + "," + rect[1] + " " + rect[2] + "x" + rect[3]
                + " minimized=" + rect[4]
                + (rect[5] != -1 ? " desk=" + rect[5] + "," + rect[6]
                        + " " + rect[7] + "x" + rect[8] : " (legacy helper: no desk metrics)"));
        int[] guiPoint = port.slotGuiPoint(containerSlot);
        if (guiPoint == null) throw new DiagnoseAbort("the inventory screen closed before the hover");
        int[] target = NativeFlow.computeHoverTarget(containerSlot, rect, guiPoint);
        diag("computed target=" + target[0] + "," + target[1]
                + " (guiPoint=" + guiPoint[0] + "," + guiPoint[1]
                + " of " + guiPoint[2] + "x" + guiPoint[3] + ")");

        long aimAt = System.currentTimeMillis();
        int[] arrived = link.hover(target[0], target[1]);
        diag("hover moved: cursorReadback=" + arrived[0] + "," + arrived[1]
                + " cursorPhysical=" + arrived[2] + "," + arrived[3]
                + " (requested " + target[0] + "," + target[1] + ")");

        // ---- poll the game's own hovered slot and the LWJGL mouse
        long verifyDeadline = System.currentTimeMillis() + HOVER_VERIFY_MS;
        int hovered = port.hoveredContainerSlot();
        while (hovered != containerSlot
                && System.currentTimeMillis() < verifyDeadline) {
            checkCancelled();
            sleep(POLL_MS);
            hovered = port.hoveredContainerSlot();
        }
        long settledMs = System.currentTimeMillis() - aimAt;
        String[] snapshot = port.coordDiagnostics(containerSlot);
        String lwjglMouse = kv(snapshot, "mouseX") + "," + kv(snapshot, "mouseYBottomUp");

        boolean pass = hovered == containerSlot;
        diag("verify slot=" + containerSlot + " hovered=" + hovered
                + " settledMs=" + settledMs + " lwjglMouse=" + lwjglMouse
                + " result=" + (pass ? "PASS" : "FAIL"));

        // ---- the verdict names the layer that disagreed
        summary.add("target slot " + containerSlot + " (" + pieceName + "): "
                + (pass ? "Minecraft reports container slot " + hovered
                        + " as hovered - the cursor landed on the right slot"
                        : "NOT hovered - see the [AR-DIAG] lines above"));
        if (!pass) {
            int mouseX = parseInt(kv(snapshot, "mouseX"), -1);
            int mouseY = parseInt(kv(snapshot, "mouseYBottomUp"), -1);
            if (arrived[0] != target[0] || arrived[1] != target[1]) {
                summary.add("layer: WINDOWS moved the cursor to " + arrived[0] + ","
                        + arrived[1] + " instead of the requested " + target[0] + ","
                        + target[1] + " (virtualization / desktop layout mismatch)");
            } else if (hovered < 0) {
                summary.add("layer: the cursor reached the target but Minecraft"
                        + " (LWJGL mouse " + lwjglMouse + ") maps it onto no slot -"
                        + " the target sits outside every slot's hover region"
                        + " (layout mismatch: check guiLeft/guiTop in the chain line)");
            } else {
                summary.add("layer: LWJGL received the right position but"
                        + " GuiContainer.theSlot names slot " + hovered
                        + " instead of slot " + containerSlot
                        + " (slot mapping / hover-region mismatch)");
            }
        }
        summary.add("no item was moved, no digit was pressed, no command was sent");
        return pass;
    }

    // ------------------------------------------------------------ helpers

    private void closeScreenQuietly() {
        try {
            int kind = port.screenKind();
            if (kind == GamePort.SCREEN_INVENTORY && link.isAlive()) {
                int vk = port.inventoryKeyVk();
                if (vk > 0) {
                    link.key(vk);
                    long deadline = System.currentTimeMillis() + 500;
                    while (port.screenKind() != GamePort.SCREEN_NONE
                            && System.currentTimeMillis() < deadline) {
                        sleepQuiet(10);
                    }
                }
            }
            if (port.screenKind() == GamePort.SCREEN_INVENTORY
                    || port.screenKind() == GamePort.SCREEN_CHAT) {
                boolean closed = port.emergencyCloseScreen();
                LOG.warn("[AR-DIAG] screen closed mod-side as an emergency (the helper"
                        + " could not): closed=" + closed);
            }
        } catch (Throwable t) {
            LOG.warn("[AR-DIAG] screen cleanup problem: " + t);
        }
    }

    private static String kv(String[] snapshot, String key) {
        if (snapshot != null) {
            for (String s : snapshot) {
                if (s.startsWith(key + "=")) {
                    int sp = s.indexOf(' ');
                    return sp > 0 ? s.substring(key.length() + 1, sp) : s.substring(key.length() + 1);
                }
            }
        }
        return "?";
    }

    private static int parseInt(String s, int fallback) {
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private void diagChain(String[] snapshot) {
        if (snapshot == null) {
            diag("chain snapshot unavailable (the inventory screen is not a container)");
            return;
        }
        StringBuilder sb = new StringBuilder("chain ");
        for (String kv : snapshot) {
            if (sb.length() > 6) sb.append(' ');
            sb.append(kv);
        }
        diag(sb.toString());
    }

    private void diag(String message) {
        LOG.info("[AR-DIAG] " + message);
    }

    private void checkCancelled() throws DiagnoseAbort {
        if (cancelled.get()) throw new DiagnoseAbort("cancelled by the host");
    }

    private static void sleep(long ms) throws DiagnoseAbort {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new DiagnoseAbort("interrupted");
        }
    }

    private static void sleepQuiet(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class DiagnoseAbort extends Exception {
        private static final long serialVersionUID = 1L;

        DiagnoseAbort(String message) {
            super(message);
        }
    }

    /** Minimal cancel flag (java.util.concurrent.atomic.AtomicBoolean). */
    private static final class AtomicBooleanLite {
        private volatile boolean value;

        void set(boolean v) {
            value = v;
        }

        boolean get() {
            return value;
        }
    }
}
