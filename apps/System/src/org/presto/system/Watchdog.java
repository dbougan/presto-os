package org.presto.system;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * Keeps the app going, from its own thread: a hung main process is
 * killed, and Android starts it again (it is persistent). After more than 5
 * crashes in 10 minutes the phone restarts, once. Every crash is reported.
 */
final class Watchdog {
    private static final String TAG = "Presto.Watchdog";
    private static final long TICK_MS = 2_000;
    private static final long HANG_MS = 20_000;
    private static final int LOOP_CRASHES = 5;
    private static final long LOOP_MS = 10 * 60_000, REBOOT_AGAIN_MS = 6 * 3600_000L;
    private static final long ALIVE_MS = 15_000, DEAD_MS = 90_000;

    interface Host {
        /** False if it could not be sent (offline). */
        boolean report(String kind, String severity, JSONObject detail);
    }

    private final Context ctx;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean running = true;
    private volatile long mainBeat;
    private long pinged, alive, crashCheck;

    Watchdog(Context ctx, Host host) {
        this.ctx = ctx;
        this.host = host;
    }

    void start() {
        mainBeat = SystemClock.elapsedRealtime();
        Thread t = new Thread(() -> {
            while (running) {
                try {
                    tick(SystemClock.elapsedRealtime());
                } catch (Exception e) {
                    Log.e(TAG, "check", e);
                }
                SystemClock.sleep(TICK_MS);
            }
        }, "watchdog");
        t.setPriority(Thread.MAX_PRIORITY);
        t.start();
    }

    void stop() { running = false; }

    private void tick(long now) throws Exception {
        if (now - pinged >= 5_000) {
            pinged = now;
            main.post(() -> mainBeat = SystemClock.elapsedRealtime());
        }
        if (now - mainBeat > HANG_MS) die("the main thread hung");
        if (now - alive >= ALIVE_MS) {
            alive = now;
            Files.write(aliveFile(ctx).toPath(), (Process.myPid() + " " + now).getBytes(StandardCharsets.UTF_8));
        }
        if (now - crashCheck >= 30_000) {
            crashCheck = now;
            reportCrashes();
            rebootIfLooping(ctx);
        }
    }

    /** Ends this process at once; Android starts it again. */
    private void die(String why) {
        Log.e(TAG, why + ": restarting the app");
        writeNote(ctx, "main", "watchdog: " + why);
        Process.killProcess(Process.myPid());
    }

    // ---------------------------------------------------------------- the UI process watches this one

    private static File aliveFile(Context c) { return new File(c.getFilesDir(), "alive"); }

    /** Runs in the :ui process: kills a main process that is frozen as a whole. */
    static void guardMain(Context c) {
        Thread t = new Thread(() -> {
            while (true) {
                SystemClock.sleep(ALIVE_MS);
                try {
                    String[] f = new String(Files.readAllBytes(aliveFile(c).toPath()), StandardCharsets.UTF_8).split(" ");
                    int pid = Integer.parseInt(f[0]);
                    long age = SystemClock.elapsedRealtime() - Long.parseLong(f[1]); // negative: an earlier boot
                    if (age < DEAD_MS || pid == Process.myPid()) continue;
                    // No look in /proc first: Android hides it, even for our own processes.
                    Log.e(TAG, "the main process is frozen: killing it");
                    writeNote(c, "main", "the process was frozen");
                    Process.killProcess(pid); // only works on our own processes
                } catch (Exception e) {
                    // not written yet, or half written: next time
                }
            }
        }, "main-guard");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- crashes

    /** Keeps the stack trace of a crash for the report. Call in every process. */
    static void saveTraces(Context c, String process) {
        Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            try {
                StringWriter w = new StringWriter();
                e.printStackTrace(new PrintWriter(w));
                writeNote(c, process, "thread " + t.getName() + ": " + w);
            } catch (Throwable ignored) {
            }
            if (old != null) old.uncaughtException(t, e);
        });
    }

    private static File note(Context c, String process) { return new File(c.getFilesDir(), "crash-" + process + ".txt"); }

    private static void writeNote(Context c, String process, String text) {
        try {
            if (text.length() > 8_000) text = text.substring(0, 8_000);
            Files.write(note(c, process).toPath(), text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "crash note: " + e);
        }
    }

    /** What a crash is, or null for an ordinary end (update, shutdown). */
    static String crashKind(ApplicationExitInfo e) {
        switch (e.getReason()) {
            case ApplicationExitInfo.REASON_CRASH: return "crash";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "native crash";
            case ApplicationExitInfo.REASON_ANR: return "not responding";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "failed to start";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "out of memory";
            case ApplicationExitInfo.REASON_SIGNALED: return "killed";
            default: return null;
        }
    }

    private static List<ApplicationExitInfo> exits(Context c) {
        return c.getSystemService(ActivityManager.class).getHistoricalProcessExitReasons(null, 0, 0); // newest first
    }

    private static long readLong(File f) {
        try {
            return Long.parseLong(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return 0;
        }
    }

    /** Reports each crash once; those from while we were offline follow later. */
    private void reportCrashes() throws Exception {
        File loop = new File(ctx.getFilesDir(), "crash-loop.json");
        if (loop.exists()) {
            String text = new String(Files.readAllBytes(loop.toPath()), StandardCharsets.UTF_8);
            JSONObject d;
            try {
                d = new JSONObject(text);
            } catch (org.json.JSONException e) {
                d = new JSONObject(); // cut off by the reboot
            }
            if (!host.report("crash_loop", "critical", d)) return;
            loop.delete();
        }
        File f = new File(ctx.getFilesDir(), "crash-reported");
        long last = Math.max(readLong(f), System.currentTimeMillis() - 24 * 3600_000L);
        List<ApplicationExitInfo> all = exits(ctx);
        for (int i = all.size() - 1; i >= 0; i--) {
            ApplicationExitInfo e = all.get(i);
            String kind = crashKind(e);
            if (kind == null || e.getTimestamp() <= last) continue;
            boolean ui = e.getProcessName().endsWith(":ui");
            JSONObject d = new JSONObject().put("part", ui ? "setup screen" : "system app").put("what", kind)
                    .put("at", Agent.iso(e.getTimestamp())).put("description", String.valueOf(e.getDescription()));
            File n = note(ctx, ui ? "ui" : "main");
            if (Math.abs(n.lastModified() - e.getTimestamp()) < 15_000) {
                d.put("trace", new String(Files.readAllBytes(n.toPath()), StandardCharsets.UTF_8));
            } else if (e.getReason() == ApplicationExitInfo.REASON_ANR) {
                try (InputStream in = e.getTraceInputStream()) {
                    if (in != null) d.put("trace", new String(in.readNBytes(8_000), StandardCharsets.UTF_8));
                }
            }
            if (!host.report("app_crash", "warning", d)) return;
            Files.write(f.toPath(), String.valueOf(e.getTimestamp()).getBytes(StandardCharsets.UTF_8));
        }
    }

    /** At most one reboot in 6 hours, whoever asks: true takes it. */
    static synchronized boolean mayReboot(Context c) {
        long now = System.currentTimeMillis();
        File f = new File(c.getFilesDir(), "crash-reboot");
        if (Math.abs(now - readLong(f)) < REBOOT_AGAIN_MS) return false;
        try {
            Files.write(f.toPath(), String.valueOf(now).getBytes(StandardCharsets.UTF_8));
            return true;
        } catch (Exception e) {
            return false; // without the note this could become a reboot loop
        }
    }

    /** More than 5 crashes in 10 minutes → one reboot, and no reboot loop. */
    static void rebootIfLooping(Context c) {
        long now = System.currentTimeMillis();
        int n = 0;
        for (ApplicationExitInfo e : exits(c)) {
            if (crashKind(e) != null && now - e.getTimestamp() < LOOP_MS) n++;
        }
        if (n <= LOOP_CRASHES || !mayReboot(c)) return;
        Log.e(TAG, n + " crashes in 10 minutes: rebooting once");
        // Android forgets the latest crashes in a reboot: keep a report for later.
        try {
            JSONObject d = new JSONObject().put("crashes", n).put("at", Agent.iso(now)).put("rebooted", true);
            File last = note(c, "main"), ui = note(c, "ui");
            if (ui.lastModified() > last.lastModified()) last = ui;
            if (now - last.lastModified() < LOOP_MS) {
                d.put("trace", new String(Files.readAllBytes(last.toPath()), StandardCharsets.UTF_8));
            }
            Files.write(new File(c.getFilesDir(), "crash-loop.json").toPath(), d.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.w(TAG, "crash loop report: " + e);
        }
        c.getSystemService(PowerManager.class).reboot(null);
    }

    /** Crashes and kills of our processes in the last day. */
    static int crashes24h(Context c) {
        long since = System.currentTimeMillis() - 24 * 3600_000L;
        int n = 0;
        for (ApplicationExitInfo e : exits(c)) if (e.getTimestamp() >= since && crashKind(e) != null) n++;
        return n;
    }
}
