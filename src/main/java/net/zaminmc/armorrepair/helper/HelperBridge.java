package net.zaminmc.armorrepair.helper;

import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import net.zaminmc.armorrepair.ArmorRepair;

/**
 * Owns the ArmorRepairHelper exe: unpacks it from the mod jar into the mod's
 * config folder (<gameDir>/config/armorrepair/, v4.1.0 - it used to be a
 * temp dir, which made it invisible to users and got wiped by disk cleanup),
 * starts it with the Minecraft JVM pid, speaks the line protocol over its
 * stdin/stdout and keeps it alive for the whole game session (Abaser-style
 * mod-owned helper).
 *
 * Lifecycle guarantees (the helper must never outlive Minecraft):
 *   1. the JVM shutdown hook sends QUIT and destroys the process;
 *   2. if the JVM dies hard, the helper's stdin pipe closes -> EOF -> exit;
 *   3. the helper also watches the JVM pid handle directly.
 *
 * Protocol safety: commands are strictly sequential (one line in, one line
 * out) and every command+response pair is serialized under the protocol
 * lock - the heartbeat PING and a repair flow's commands share one pipe, so
 * an unserialized PING could consume the flow's response (and vice versa).
 * If a response ever times out the bridge declares the helper dead, kills it
 * and the next use starts a fresh process - a desynchronized pipe must never
 * be reused.
 */
public final class HelperBridge {

    private static final String RESOURCE = "/assets/armorrepair/native/ArmorRepairHelper.exe";
    /** Unpacked next to the exe so users who find the folder know what it is. */
    private static final String README_TEXT =
            "ArmorRepairHelper.exe belongs to the ArmorRepair mod. It performs the\n"
            + "real key presses and cursor moves for the repair keybind (the mod\n"
            + "itself never fakes player input). It is started and stopped by the\n"
            + "mod automatically and is safe to delete - the mod recreates it from\n"
            + "its jar on the next start.\n";
    private static final long CMD_TIMEOUT_MS = 2500;

    private static Process process;
    private static OutputStream stdin;
    private static Thread pump;
    private static Thread heartbeat;
    private static final BlockingQueue<String> responses = new LinkedBlockingQueue<String>();

    private static volatile boolean alive;
    private static volatile boolean stopRequested;
    private static String exePath;
    private static String version = "?";
    /** Raw DPI fields from the HELLO handshake ("pA=1 hA=1 wA=0 matched=1")
     *  or "legacy" for a pre-4.1.0 helper - verbatim for the diagnostics. */
    private static volatile String dpiStatus = "legacy";
    private static long lastRestartAttempt;
    private static long startedAt;
    private static final Object START_LOCK = new Object();
    /** Serializes one command+response over the shared pipe (see header). */
    private static final Object PROTOCOL_LOCK = new Object();

    private HelperBridge() {
    }

    // ------------------------------------------------------------ lifecycle

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /** True when the helper is running and answering. */
    public static boolean isAlive() {
        return alive && process != null && process.isAlive();
    }

    public static String getVersion() {
        return version;
    }

    /** The verbatim HELLO DPI diagnostic (pA/hA/wA/matched) or "legacy". */
    public static String getDpiStatus() {
        return dpiStatus;
    }

    public static long getStartedAt() {
        return startedAt;
    }

    /**
     * Make sure a healthy helper is running (starts or restarts it).
     *
     * @return an error description, or null when the helper is up
     */
    public static String ensureAlive() {
        synchronized (START_LOCK) {
            if (isAlive()) return null;
            long now = System.currentTimeMillis();
            if (now - lastRestartAttempt < 3000) {
                return "helper restart throttled (previous attempt "
                        + (now - lastRestartAttempt) + "ms ago)";
            }
            lastRestartAttempt = now;
            stop();
            stopRequested = false;
            try {
                Path exe = unpack();
                ProcessBuilder pb = new ProcessBuilder(
                        exe.toString(), String.valueOf(getJvmPid()));
                pb.redirectErrorStream(true);
                process = pb.start();
                stdin = process.getOutputStream();
                startedAt = System.currentTimeMillis();
                synchronized (PROTOCOL_LOCK) {
                    responses.clear();
                }
                pump = new Thread(new ResponsePump(), "ArmorRepair-HelperPump");
                pump.setDaemon(true);
                pump.start();
                String hello = rawCommand("HELLO", 4000);
                if (hello == null || !hello.startsWith("OK")) {
                    String detail = hello == null ? "no answer to HELLO" : hello;
                    shutdownProcess();
                    return "helper handshake failed: " + detail;
                }
                // HELLO ran under the protocol lock already (rawCommand), so
                // the fresh process cannot have stale responses queued
                String body = hello.length() > 3 ? hello.substring(3).trim() : "";
                // v4.1.0: "4.1.0 pA=1 hA=1 wA=0 matched=1" - version is the
                // first token, the rest is the verbatim DPI diagnostic
                String[] tokens = body.split("\\s+");
                version = tokens.length > 0 ? tokens[0] : "?";
                StringBuilder dpi = new StringBuilder();
                for (int i = 1; i < tokens.length; i++) {
                    if (tokens[i].contains("=")) {
                        if (dpi.length() > 0) dpi.append(' ');
                        dpi.append(tokens[i]);
                    }
                }
                dpiStatus = dpi.length() > 0 ? dpi.toString() : "legacy";
                alive = true;
                ArmorRepair.LOGGER.info("[helper] started " + exe.getFileName()
                        + " (version " + version + ", " + getPidOf(process)
                        + ", jvm pid " + getJvmPid() + ", dpi " + dpiStatus + ")");
                if (heartbeat == null) {
                    heartbeat = new Thread(new Heartbeat(), "ArmorRepair-HelperPing");
                    heartbeat.setDaemon(true);
                    heartbeat.start();
                }
                return null;
            } catch (Throwable t) {
                process = null;
                alive = false;
                return "helper failed to start: " + t;
            }
        }
    }

    /** Stop the helper (shutdown hook, restart, world unload). */
    public static void stop() {
        stopRequested = true;
        alive = false;
        if (process != null) {
            try {
                rawCommand("QUIT", 250);
            } catch (Throwable ignored) {
            }
            shutdownProcess();
            process = null;
        }
        stdin = null;
    }

    private static void shutdownProcess() {
        Process p = process;
        if (p == null) return;
        try {
            p.destroy();
            long deadline = System.currentTimeMillis() + 1000;
            while (p.isAlive() && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            if (p.isAlive()) p.destroyForcibly();
        } catch (Throwable ignored) {
        }
    }

    /**
     * Unpack the bundled exe into the mod's config folder
     * (<gameDir>/config/armorrepair/ArmorRepairHelper.exe). The file is
     * refreshed whenever the bundled bytes differ (mod update); it is NOT
     * deleted on exit - it lives in the config folder, visible and owned by
     * the mod, and a leftover exe is harmlessly overwritten on the next
     * start. A short README next to it explains what it is.
     */
    private static Path unpack() throws IOException {
        InputStream in = HelperBridge.class.getResourceAsStream(RESOURCE);
        if (in == null) throw new IOException("helper exe missing from the mod jar: " + RESOURCE);
        try {
            byte[] bundled = readAll(in);
            File dir = exeDirectory();
            Files.createDirectories(dir.toPath());
            Path exe = dir.toPath().resolve("ArmorRepairHelper.exe");
            if (!Files.exists(exe) || !java.util.Arrays.equals(bundled,
                    Files.readAllBytes(exe))) {
                Files.write(exe, bundled);
            }
            File readme = new File(dir, "README.txt");
            if (!readme.exists()) {
                Files.write(readme.toPath(), README_TEXT.getBytes("UTF-8"));
            }
            File f = exe.toFile();
            f.setExecutable(true, false);
            f.setReadable(true, false);
            exePath = exe.toString();
            return exe;
        } finally {
            in.close();
        }
    }

    /** <configDir>/armorrepair (falls back to ./config/armorrepair). */
    private static File exeDirectory() {
        File base = net.zaminmc.armorrepair.ArmorRepairConfig.getConfigDir();
        if (base == null) base = new File("config");
        return new File(base, "armorrepair");
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static long getJvmPid() {
        try {
            String name = ManagementFactory.getRuntimeMXBean().getName(); // "pid@host"
            return Long.parseLong(name.split("@")[0]);
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * Java 8 exposes no portable pid for a Process object - the hash code is
     * logged for correlation only, NOT as an OS pid (the real JVM pid is
     * passed to the helper as argv[1] and logged at start).
     */
    private static String getPidOf(Process p) {
        try {
            return "handle#" + String.valueOf(p.hashCode());
        } catch (Throwable t) {
            return "?";
        }
    }

    // -------------------------------------------------------------- protocol

    /**
     * Send one line and wait for THE response to that line. Serialized under
     * the protocol lock: the heartbeat thread and the repair flow both use
     * this pipe, and without the lock a concurrent PING could consume the
     * flow's response (or the flow could consume the PONG) - both sides
     * would then see a protocol violation that never happened.
     */
    private static String rawCommand(String line, long timeoutMs) {
        synchronized (PROTOCOL_LOCK) {
            OutputStream out = stdin;
            Process p = process;
            if (out == null || p == null || !p.isAlive()) return null;
            try {
                out.write((line + "\n").getBytes("US-ASCII"));
                out.flush();
            } catch (IOException e) {
                return null;
            }
            try {
                return responses.poll(timeoutMs, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /**
     * Send one command and require an OK response.
     *
     * @throws HelperException on timeout/ERR - the helper is declared dead
     */
    public static void command(String line) throws HelperException {
        String r = rawCommand(line, CMD_TIMEOUT_MS);
        if (r == null) {
            alive = false;
            throw new HelperException("helper did not answer '" + line + "'");
        }
        if (!r.startsWith("OK")) {
            throw new HelperException("helper refused '" + line + "': " + r);
        }
    }

    /**
     * v4.4.4: hold {@code modVk} down, tap {@code keyVk}, release
     * {@code modVk} (MCHORD, helper 4.2.0+) - the vanilla Ctrl+Q
     * whole-stack drop as one real input chord.
     *
     * @return false when the running helper predates MCHORD (it answers
     *         ERR UNKNOWN; memoized for the process lifetime) - callers
     *         fall back to tapping the key once per item
     * @throws HelperException on transport problems (the helper is declared
     *         dead and the caller treats the op as failed)
     */
    public static boolean chord(int modVk, int keyVk) throws HelperException {
        if (!chordSupported) return false;
        try {
            command("MCHORD 0x" + Integer.toHexString(modVk)
                    + " 0x" + Integer.toHexString(keyVk));
            return true;
        } catch (HelperException e) {
            String m = e.getMessage();
            if (m != null && m.contains("ERR UNKNOWN")) {
                // a pre-4.2.0 helper: MCHORD is not in its command table
                chordSupported = false;
                return false;
            }
            throw e;
        }
    }

    /** Memoized MCHORD capability (false once the helper answered ERR UNKNOWN). */
    private static volatile boolean chordSupported = true;

    /**
     * Real window rects never exceed the 16-bit virtual-desktop coordinate
     * space. A reply outside it means the helper measured geometry no
     * window ever had - live build 9 reported a client origin of
     * -1141505040 and build 13 one of -1091305472, both later root-caused
     * to the helper's own uninitialized POINT handed to ClientToScreen
     * (fixed in build 14); the check stays for stale/recycled windows and
     * any future read bug - such numbers must never drive a cursor move.
     */
    static boolean rectPlausible(int x, int y, int w, int h) {
        return Math.abs(x) <= 65535 && Math.abs(y) <= 65535
                && w > 0 && w <= 65535 && h > 0 && h <= 65535;
    }

    /**
     * @return {x, y, w, h, minimized, vx, vy, vw, vh} of the MC window
     *         client area; the virtual-desktop fields are -1 when the
     *         helper predates protocol 4.1.0.
     */
    public static int[] winRect() throws HelperException {
        String r = rawCommand("WINRECT", CMD_TIMEOUT_MS);
        if (r == null) {
            alive = false;
            throw new HelperException("helper did not answer WINRECT");
        }
        if (!r.startsWith("OK")) throw new HelperException("WINRECT: " + r);
        int[] rect;
        try {
            String[] parts = r.substring(3).trim().split("\\s+");
            rect = new int[]{
                    Integer.parseInt(parts[0]), Integer.parseInt(parts[1]),
                    Integer.parseInt(parts[2]), Integer.parseInt(parts[3]),
                    Integer.parseInt(parts[4]),
                    parts.length > 5 ? Integer.parseInt(parts[5]) : -1,
                    parts.length > 6 ? Integer.parseInt(parts[6]) : -1,
                    parts.length > 7 ? Integer.parseInt(parts[7]) : -1,
                    parts.length > 8 ? Integer.parseInt(parts[8]) : -1};
        } catch (Exception e) {
            throw new HelperException("bad WINRECT reply: " + r);
        }
        if (!rectPlausible(rect[0], rect[1], rect[2], rect[3])) {
            alive = false; // a fresh process re-discovers the window from scratch
            throw new HelperException("implausible WINRECT reply: " + r);
        }
        return rect;
    }

    /**
     * Move the cursor onto a slot with a REAL input event (helper protocol
     * v4: SendInput absolute move; v4.1.0: the helper verifies the arrival
     * with a GetCursorPos/GetPhysicalCursorPos readback and refuses the
     * move when the physical cursor did not reach the requested point).
     * The coordinates are SCREEN coordinates - the caller computes them
     * from the window rect (client origin + GUI point scaled by
     * client-pixels-per-GUI-pixel).
     *
     * @return {actualX, actualY, physicalX, physicalY} as read back
     */
    public static int[] hover(int screenX, int screenY) throws HelperException {
        String r = rawCommand("MHOVER " + screenX + " " + screenY, CMD_TIMEOUT_MS);
        if (r == null) {
            alive = false;
            throw new HelperException("helper did not answer MHOVER");
        }
        if (r.startsWith("ERR MOVE")) {
            // "ERR MOVE <requestedX> <requestedY> <actualX> <actualY>" -
            // Windows moved the cursor somewhere else than the requested
            // screen point; report BOTH points so the failure layer
            // (normalization / virtualization / desktop layout) is
            // attributable from the log
            int[] p = parseLineNumbers(r, 4);
            if (p != null) {
                throw new HelperException("the cursor did not reach the target: requested "
                        + p[0] + "," + p[1] + ", Windows reports " + p[2] + "," + p[3]
                        + " (delta " + (p[2] - p[0]) + "," + (p[3] - p[1]) + ")"
                        + " - refused by the helper's post-move readback");
            }
            throw new HelperException("helper refused 'MHOVER " + screenX + " " + screenY
                    + "': " + r);
        }
        if (!r.startsWith("OK")) {
            throw new HelperException("helper refused 'MHOVER " + screenX + " " + screenY
                    + "': " + r);
        }
        int[] p = parseLineNumbers(r, 4);
        return p != null ? p : new int[]{-1, -1, -1, -1};
    }

    /** Parse the first {@code count} integers after the reply verb. */
    private static int[] parseLineNumbers(String reply, int count) {
        try {
            int sp = reply.indexOf(' ');
            if (sp < 0) return null;
            String[] parts = reply.substring(sp + 1).trim().split("\\s+");
            int[] out = new int[count];
            for (int i = 0; i < count; i++) {
                out[i] = i < parts.length ? Integer.parseInt(parts[i]) : -1;
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** Save the player's cursor position (once per repair flow). */
    public static void saveCursor() throws HelperException {
        command("MSAVE");
    }

    /**
     * Restore the cursor position saved by {@link #saveCursor()}. No-op
     * failure (nothing saved / helper gone) - callers use best effort.
     */
    public static void restoreCursor() throws HelperException {
        command("MREST");
    }

    /** Tap a Windows virtual key (down, holdMs, up). */
    public static void key(int vk) throws HelperException {
        command("MKEY 0x" + Integer.toHexString(vk));
    }

    /**
     * v4.6.0 (helper 4.3.0, protocol command MBTN): press or release a
     * mouse button as a REAL SendInput event. The helper refuses a DOWN
     * when the Minecraft window is not the foreground window (ERR FOCUS);
     * an UP always succeeds so a held button can never stay stuck.
     *
     * @throws HelperException on transport problems or refusals (a
     *         pre-4.3.0 helper answers ERR UNKNOWN - callers fall back)
     */
    public static void mouseButton(int button, boolean down) throws HelperException {
        String name = button == HelperLink.MOUSE_LEFT ? "L"
                : button == HelperLink.MOUSE_RIGHT ? "R"
                : button == HelperLink.MOUSE_MIDDLE ? "M" : null;
        if (name == null) {
            throw new HelperException("bad mouse button id " + button);
        }
        command("MBTN " + name + " " + (down ? "1" : "0"));
    }

    // -------------------------------------------------------------- threads

    private static final class ResponsePump implements Runnable {
        public void run() {
            try {
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getInputStream(), "US-ASCII"));
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) responses.offer(line);
                }
            } catch (Throwable ignored) {
            }
            alive = false; // EOF: process gone
        }
    }

    private static final class Heartbeat implements Runnable {
        public void run() {
            while (!stopRequested) {
                try {
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                }
                if (stopRequested || !isAlive()) continue;
                String r = rawCommand("PING", 1500);
                if (r == null || !"PONG".equals(r)) {
                    alive = false;
                    ArmorRepair.LOGGER.warn("[helper] missed PING - helper considered dead; "
                            + "it will be restarted on the next repair flow");
                }
            }
        }
    }

    /** Thrown when the helper is dead or refuses a command. */
    public static final class HelperException extends Exception {
        private static final long serialVersionUID = 1L;

        HelperException(String message) {
            super(message);
        }
    }
}
