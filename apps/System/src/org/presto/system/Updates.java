package org.presto.system;

import android.content.Context;
import android.os.Build;
import android.os.RecoverySystem;
import android.os.UpdateEngine;
import android.os.UpdateEngineCallback;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import javax.net.ssl.HttpsURLConnection;

/**
 * Installs system updates. The server only delivers:
 * Android checks the release key (update_engine), so a bad server can't
 * install its own code. Our apps come with the system.
 *
 * One update at a time, kept in update.json, so it carries on after a
 * restart: downloading → waiting → installing → reboot → done | failed.
 * Installing and rebooting wait until nobody is in front of the phone.
 */
public final class Updates {
    private static final String TAG = "Presto.Updates";
    private static final File OTA_DIR = new File("/data/ota_package");
    private static final long SPARE = 4L << 30; // in addition to reservedBytes
    private static final long MAX_BYTES_PER_S = 12_000_000; // leaves Wi-Fi and the CPU to the rest

    /** Where a package comes from. */
    public interface Source {
        /** An open connection to the package, before connecting. */
        HttpsURLConnection open(String updateId) throws Exception;
    }

    /** What the updater needs from the rest of the app. */
    interface Host {
        /** Nobody is using the phone: it may restart now. */
        boolean idle();

        int awaitResult(UpdateEngine engine, LinkedBlockingQueue<Integer> result) throws InterruptedException;

        long reservedBytes();

        /** Whether updates may come from there; opens no connection. */
        boolean acceptsSource(String name);

        /** By the name it was handed in with; null if it no longer exists. */
        Source source(String name);

        /** Ends everything cleanly and restarts the phone; returns only if it could not. */
        void reboot(String why);

        /** False if there is no connection. */
        boolean event(String kind, String severity, JSONObject detail);
    }

    private final Context ctx;
    private final Host host;
    private final File stateFile;
    private volatile JSONObject st; // null = nothing yet; replaced, never changed in place
    private volatile boolean running = true;
    private final Thread thread = new Thread(this::loop, "updates");

    Updates(Context ctx, Host host) {
        this.ctx = ctx;
        this.host = host;
        this.stateFile = new File(ctx.getFilesDir(), "update.json");
        try {
            st = new JSONObject(new String(Files.readAllBytes(stateFile.toPath()), StandardCharsets.UTF_8));
        } catch (Exception e) {
            st = null;
        }
    }

    void start() {
        // Check the source again before resuming even a fully cached
        // download. A reboot that already happened still needs its result reported.
        if (st != null && !host.acceptsSource(st.optString("source"))) {
            String p = phase();
            if (p.equals("downloading") || p.equals("waiting") || p.equals("installing")
                    || (p.equals("reboot") && bootCount() == st.optInt("boot_count"))) {
                fail("unsupported update source");
                if (!phase().equals("failed")) st = null; // do not resume if saving failed
            }
        }
        thread.start();
    }

    void stop() {
        running = false;
        thread.interrupt();
    }

    /** For the status report; null if there has never been an update. */
    JSONObject status() { return st; }

    /** The install_update command; throws to refuse it. */
    synchronized void request(String source, JSONObject a) throws Exception {
        if (!host.acceptsSource(source)) throw new IllegalArgumentException("unsupported update source");
        String id = a.getString("update_id"), kind = a.getString("kind"), sha = a.getString("sha256");
        if (!id.matches("[0-9a-f]{32}") || !sha.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("bad update");
        if (!kind.equals("os")) {
            throw new IllegalArgumentException("unknown update kind " + kind);
        }
        String phase = phase();
        if (phase.equals("installing") || phase.equals("reboot")) {
            throw new IllegalStateException("another update is being installed");
        }
        save(new JSONObject().put("update_id", id).put("kind", kind).put("version", a.optString("version"))
                .put("size", a.getLong("size")).put("sha256", sha).put("phase", "downloading").put("source", source));
        Log.i(TAG, "asked to install " + kind + " " + a.optString("version"));
        notifyAll();
    }

    private String phase() {
        JSONObject s = st;
        return s == null ? "" : s.optString("phase");
    }

    private void save(JSONObject s) throws IOException {
        File tmp = new File(stateFile.getPath() + ".tmp");
        Files.write(tmp.toPath(), s.toString().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(stateFile)) throw new IOException("rename " + tmp);
        st = s;
    }

    private JSONObject with(String key, Object value) throws Exception {
        return new JSONObject(st.toString()).put(key, value);
    }

    private synchronized void progress(String id, int pct) throws Exception {
        if (!id.equals(st.optString("update_id"))) throw new Superseded(); // a newer request came in
        if (pct != st.optInt("progress", -1)) st = with("progress", pct); // not worth a write
    }

    private static final class Superseded extends Exception {}

    private void loop() {
        int failures = 0;
        while (running) {
            String id = st == null ? "" : st.optString("update_id");
            try {
                switch (phase()) {
                    case "downloading":
                        download(id);
                        synchronized (this) {
                            if (id.equals(st.optString("update_id"))) save(with("phase", "waiting"));
                        }
                        break;
                    case "waiting":
                        if (!host.idle()) {
                            Thread.sleep(5_000);
                            break;
                        }
                        synchronized (this) {
                            if (!id.equals(st.optString("update_id"))) break;
                            save(with("phase", "installing").put("progress", 0));
                        }
                        install();
                        break;
                    case "installing": // the app was restarted in the middle
                        install();
                        break;
                    case "reboot":
                        if (bootCount() != st.optInt("boot_count")) {
                            finish();
                        } else if (host.idle()) {
                            host.reboot("update");
                            Thread.sleep(60_000); // the reboot failed, or something stopped it
                        } else {
                            Thread.sleep(5_000);
                        }
                        break;
                    default:
                        synchronized (this) {
                            report();
                            if (!phase().equals("downloading")) wait(unreported() ? 5_000 : 60_000);
                        }
                }
                failures = 0;
            } catch (InterruptedException e) {
                // stop()
            } catch (Superseded e) {
                failures = 0;
            } catch (Exception e) {
                Log.w(TAG, phase() + ": " + e);
                // The network comes and goes; anything else won't fix itself.
                boolean retry = phase().equals("downloading") && e instanceof IOException
                        && !(e instanceof Api.ApiException);
                if (retry) {
                    try {
                        Thread.sleep(Math.min(300_000, 5_000L << Math.min(failures++, 6)));
                    } catch (InterruptedException ignored) {
                    }
                } else {
                    fail(String.valueOf(e.getMessage() == null ? e : e.getMessage()));
                }
            }
        }
    }

    private int bootCount() { return Settings.Global.getInt(ctx.getContentResolver(), Settings.Global.BOOT_COUNT, 0); }

    private void fail(String why) {
        try {
            file().delete();
            save(with("phase", "failed").put("error", why).put("unreported", true));
            report();
        } catch (Exception e) {
            Log.e(TAG, "saving the failure", e);
        }
    }

    private void done() throws Exception {
        file().delete();
        save(with("phase", "done").put("unreported", true));
        Log.i(TAG, "installed " + st);
        report();
    }

    private boolean unreported() {
        JSONObject s = st;
        return s != null && s.optBoolean("unreported");
    }

    /** After a restart there is no connection yet: kept until the server has it. */
    private synchronized void report() throws Exception {
        if (!unreported()) return;
        JSONObject detail = new JSONObject(st.toString());
        detail.remove("unreported");
        boolean failed = phase().equals("failed");
        if (!host.event(failed ? "update_failed" : "update_installed", failed ? "warning" : "info", detail)) return;
        st = detail;
        save(st);
    }

    private void needReboot(String expected) throws Exception {
        file().delete(); // already copied to where it belongs
        save(with("phase", "reboot").put("expect", expected).put("boot_count", bootCount()));
    }

    /** After the reboot: did it take? Android goes back to the old version if the new one didn't start. */
    private void finish() throws Exception {
        String now = Build.VERSION.INCREMENTAL;
        if (now.equals(st.optString("expect"))) done();
        else throw new IllegalStateException("after the reboot the phone still runs " + now);
    }

    // ---------------------------------------------------------------- download

    private File file() {
        return new File(OTA_DIR, "presto-ota.zip");
    }

    private void download(String id) throws Exception {
        long size = st.getLong("size");
        File f = file();
        if (f.length() > size) f.delete();
        if (ctx.getFilesDir().getUsableSpace() - (size - f.length()) < host.reservedBytes() + SPARE) {
            throw new IllegalStateException("not enough free space on the phone");
        }
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] b = new byte[256 << 10];
        long at = 0;
        if (f.exists()) try (InputStream in = new FileInputStream(f)) {
            for (int n; (n = in.read(b)) > 0; at += n) md.update(b, 0, n);
        }
        if (at < size) {
            Source from = host.source(st.optString("source"));
            if (from == null) throw new IllegalStateException("nothing knows this update's server any more");
            HttpsURLConnection c = from.open(id);
            c.setConnectTimeout(15_000);
            c.setReadTimeout(60_000);
            if (at > 0) c.setRequestProperty("Range", "bytes=" + at + "-");
            try (RandomAccessFile out = new RandomAccessFile(f, "rw")) {
                int code = c.getResponseCode();
                if (code == 404) throw new IllegalStateException("the server no longer has this update");
                if (code != (at > 0 ? 206 : 200)) throw new IOException("HTTP " + code);
                out.seek(at);
                long began = System.nanoTime(), got = 0;
                try (InputStream in = c.getInputStream()) {
                    for (int n; at < size && (n = in.read(b, 0, (int) Math.min(b.length, size - at))) > 0; ) {
                        out.write(b, 0, n);
                        md.update(b, 0, n);
                        at += n;
                        got += n;
                        progress(id, (int) (at * 100 / size));
                        long ahead = got * 1000 / MAX_BYTES_PER_S - (System.nanoTime() - began) / 1_000_000;
                        if (ahead > 0) Thread.sleep(ahead);
                    }
                }
                out.getFD().sync();
            } finally {
                c.disconnect();
            }
        }
        if (at < size) throw new IOException("the connection closed early");
        if (!hex(md.digest()).equals(st.getString("sha256"))) {
            throw new GeneralSecurityException("the downloaded file is damaged");
        }
        Log.i(TAG, "downloaded " + size + " bytes");
    }

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }

    private void install() throws Exception {
        Log.i(TAG, "installing " + st);
        installOs();
    }

    // ---------------------------------------------------------------- system

    private void installOs() throws Exception {
        LinkedBlockingQueue<Integer> result = new LinkedBlockingQueue<>();
        int[] engineState = {-1};
        UpdateEngine engine = new UpdateEngine();
        engine.bind(new UpdateEngineCallback() {
            @Override
            public void onStatusUpdate(int status, float percent) {
                engineState[0] = status;
                try {
                    if (status == UpdateEngine.UpdateStatusConstants.DOWNLOADING) progress(st.optString("update_id"), Math.round(percent * 100));
                } catch (Exception ignored) {
                }
            }

            @Override
            public void onPayloadApplicationComplete(int error) { result.add(error); }
        });
        try {
            for (int i = 0; i < 50 && engineState[0] < 0; i++) Thread.sleep(100); // bind() reports the state
            String expected = st.optString("expect");
            switch (engineState[0]) {
                case UpdateEngine.UpdateStatusConstants.UPDATED_NEED_REBOOT:
                    if (expected.isEmpty()) throw new IllegalStateException("another system update waits for a reboot");
                    needReboot(expected);
                    return;
                case UpdateEngine.UpdateStatusConstants.IDLE:
                    expected = apply(engine);
                    break;
                default: // still at it from before a restart of this app
                    if (expected.isEmpty()) throw new IllegalStateException("update_engine is busy");
            }
            int error = host.awaitResult(engine, result);
            if (error != UpdateEngine.ErrorCodeConstants.SUCCESS) {
                throw new IllegalStateException("update_engine error " + error);
            }
            needReboot(expected);
        } finally {
            engine.unbind();
        }
    }

    /** Checks the package, starts update_engine and returns the new build number. */
    private String apply(UpdateEngine engine) throws Exception {
        File f = file();
        RecoverySystem.verifyPackage(f, null, null); // signed with our release key
        try (ZipFile z = new ZipFile(f)) {
            Map<String, String> m = new HashMap<>();
            for (String l : lines(z, "META-INF/com/android/metadata")) {
                int i = l.indexOf('=');
                if (i > 0) m.put(l.substring(0, i), l.substring(i + 1));
            }
            if (!"AB".equals(m.get("ota-type"))) throw new IllegalArgumentException("not an A/B system update");
            if (!Build.DEVICE.equals(m.get("pre-device"))) throw new IllegalArgumentException("this update is for another phone model");
            if (Long.parseLong(m.get("post-timestamp")) * 1000 <= Build.TIME) {
                throw new IllegalArgumentException("this system is not newer than the one on the phone");
            }
            long offset = -1;
            for (String p : m.getOrDefault("ota-streaming-property-files", "").trim().split(",")) {
                String[] x = p.split(":");
                if (x[0].equals("payload.bin")) offset = Long.parseLong(x[1]);
            }
            String build = m.get("post-build-incremental");
            if (offset < 0 || build == null) throw new IllegalArgumentException("the update package is incomplete");
            File care = new File(OTA_DIR, "care_map.pb"); // lets the new system check its partitions at first boot
            care.delete();
            ZipEntry ce = z.getEntry("care_map.pb");
            if (ce != null) {
                try (InputStream in = z.getInputStream(ce)) {
                    Files.copy(in, care.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
                care.setReadable(true, false);
            }
            f.setReadable(true, false);
            save(with("expect", build));
            engine.applyPayload("file://" + f, offset, 0, lines(z, "payload_properties.txt").toArray(new String[0]));
            return build;
        }
    }

    private static List<String> lines(ZipFile z, String name) throws IOException {
        ZipEntry e = z.getEntry(name);
        if (e == null) throw new IllegalArgumentException("not a system update: " + name + " is missing");
        List<String> out = new ArrayList<>();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(z.getInputStream(e), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) out.add(l);
        }
        return out;
    }
}
