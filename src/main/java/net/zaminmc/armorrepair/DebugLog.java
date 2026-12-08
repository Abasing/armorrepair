package net.zaminmc.armorrepair;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;

/**
 * v4.5.0 THE CLIENT-SIDE DEBUG LOG - the mod's own log file, saved exactly
 * the way Minecraft saves latest.log:
 *
 *   <gameDir>/logs/armorrepair-latest.log          (plain text, this session)
 *   <gameDir>/logs/armorrepair-YYYY-MM-DD-N.log.gz (rotated history archives)
 *
 * On every game start the previous armorrepair-latest.log is gzip-rotated
 * into a dated archive (Minecraft's Log4J rotation model), so the full
 * history of every session stays trackable. The file records EVERYTHING,
 * big to tiny, regardless of the /armorrepair debug switch (that switch
 * only controls the console; this file is always complete):
 *
 *   - every flow event: trigger source, piece selection (with the "why"),
 *     staging slot decision, every click with its packet parameters, every
 *     verification/poll result, every send, watch transitions, restore
 *     attempts and re-clicks, rollback, the outcome and its duration
 *   - the PVP edge cases this file exists for: damage taken while the
 *     inventory is open near a swap (the "inventory close failure" chain),
 *     a flow-opened inventory left open at flow end (INVENTORY_LEFT_OPEN),
 *     a wear-back that did not land (and the recovery sweep that follows)
 *   - every chat/system line the server sends (context for every decision)
 *   - screen open/close transitions, input-lock engage/release, QoL
 *     interventions, AimHelper changes, command invocations, config reloads
 *
 * Everything is best-effort: any IO error is swallowed (this must never
 * crash or slow the game), the writer is synchronized (the flow runs on
 * background threads), and every line is flushed immediately so a crash
 * never loses the tail.
 */
public final class DebugLog {

    private static final Object LOCK = new Object();
    private static File logsDir;
    private static File latestFile;
    private static Writer writer;
    private static boolean failed;
    /** Game-session uptime in ms, for the timestamp prefix. */
    private static long startedAtMs;
    private static final SimpleDateFormat TIME =
            new SimpleDateFormat("HH:mm:ss.SSS");

    private DebugLog() {
    }

    /**
     * Rotate the previous latest log and open a fresh one. Called once from
     * the mod's preInit (client side).
     */
    public static void init(File gameDir) {
        synchronized (LOCK) {
            try {
                logsDir = new File(gameDir, "logs");
                if (!logsDir.exists()) {
                    logsDir.mkdirs();
                }
                latestFile = new File(logsDir, "armorrepair-latest.log");
                rotateExisting();
                writer = new PrintWriter(new OutputStreamWriter(
                        new FileOutputStream(latestFile, true),
                        Charset.forName("UTF-8")), true);
                startedAtMs = System.currentTimeMillis();
                log("mod", "debug log opened (" + latestFile.getAbsolutePath()
                        + ") - every flow event, click, verification, send, "
                        + "watch tick, screen change and combat marker lands here");
            } catch (Throwable t) {
                failed = true;
            }
        }
    }

    /** One event line. Never throws, never blocks the game meaningfully. */
    public static void log(String tag, String message) {
        synchronized (LOCK) {
            if (writer == null || failed) {
                return;
            }
            try {
                long up = System.currentTimeMillis() - startedAtMs;
                writer.write("[" + TIME.format(new Date()) + "] [AR/" + tag + "/"
                        + Thread.currentThread().getName() + "] " + message
                        + System.lineSeparator());
            } catch (Throwable t) {
                failed = true; // stop trying after the first IO failure
                try {
                    writer.close();
                } catch (Throwable ignored) {
                }
                writer = null;
            }
        }
    }

    /** Convenience overload: level-first signature matching the brain logs. */
    public static void log(String level, String tag, String message) {
        log(tag, "[" + level + "] " + message);
    }

    /** The absolute path of the current latest log (for /armorrepair log). */
    public static String latestPath() {
        synchronized (LOCK) {
            return latestFile == null ? "(not opened yet)"
                    : latestFile.getAbsolutePath();
        }
    }

    /** Flush + close on shutdown so the last lines survive a crash-free exit. */
    public static void close() {
        synchronized (LOCK) {
            if (writer != null) {
                try {
                    log("mod", "debug log closed (clean shutdown)");
                    writer.flush();
                    writer.close();
                } catch (Throwable ignored) {
                }
                writer = null;
            }
        }
    }

    /** gzip the previous armorrepair-latest.log into armorrepair-DATE-N.log.gz. */
    private static void rotateExisting() {
        if (latestFile == null || !latestFile.exists()
                || latestFile.length() == 0) {
            return;
        }
        String date = new SimpleDateFormat("yyyy-MM-dd").format(new Date());
        File target = new File(logsDir, "armorrepair-" + date + "-1.log.gz");
        int n = 1;
        while (target.exists() && n < 1000) {
            n++;
            target = new File(logsDir, "armorrepair-" + date + "-" + n + ".log.gz");
        }
        FileOutputStream fos = null;
        java.util.zip.GZIPOutputStream gz = null;
        java.io.FileInputStream fis = null;
        try {
            fos = new FileOutputStream(target);
            gz = new java.util.zip.GZIPOutputStream(fos);
            fis = new java.io.FileInputStream(latestFile);
            byte[] buf = new byte[8192];
            int read;
            while ((read = fis.read(buf)) > 0) {
                gz.write(buf, 0, read);
            }
            gz.finish();
            latestFile.delete(); // the archive holds the history now
        } catch (Throwable t) {
            // rotation is best-effort; keep the old file on any failure
            if (target.exists()) {
                target.delete();
            }
        } finally {
            try {
                if (fis != null) fis.close();
            } catch (Throwable ignored) {
            }
            try {
                if (gz != null) gz.close();
            } catch (Throwable ignored) {
            }
        }
    }
}
