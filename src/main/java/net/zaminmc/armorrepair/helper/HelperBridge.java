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
                version = hello.length() > 3 ? hello.substring(3).trim() : "?";
                alive = true;
                ArmorRepair.LOGGER.info("[helper] started " + exe.getFileName()
                        + " (version " + version + ", " + getPidOf(process)
                        + ", jvm pid " + getJvmPid() + ")");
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
     * Real window rects never exceed the 16-bit virtual-desktop coordinate
     * space. A reply outside it means the helper measured a stale or
     * recycled window (the live 4.1.0 run reported a client origin of
     * -1141505040) - such numbers must never drive a cursor move.
     */
    static boolean rectPlausible(int x, int y, int w, int h) {
        return Math.abs(x) <= 65535 && Math.abs(y) <= 65535
                && w > 0 && w <= 65535 && h > 0 && h <= 65535;
    }

    /** @return {x, y, w, h, minimized} of the MC window client area. */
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
                    Integer.parseInt(parts[4])};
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
     * v4: SendInput absolute move). The coordinates are SCREEN coordinates -
     * the caller computes them from the window rect (client origin + GUI
     * point scaled by client-pixels-per-GUI-pixel).
     */
    public static void hover(int screenX, int screenY) throws HelperException {
        command("MHOVER " + screenX + " " + screenY);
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

    /** Type literal text into whatever the MC client is showing (WM_CHAR). */
    public static void type(String text) throws HelperException {
        StringBuilder sb = new StringBuilder(text.length() + 8);
        sb.append("MCHAR ");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') continue; // control chars never sent raw
            sb.append(c);
        }
        command(sb.toString());
    }

    public static void pressEnter() throws HelperException {
        key(0x0D); // VK_RETURN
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
