package org.presto.system;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.HardwarePropertiesManager;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.RemoteException;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;
import org.presto.api.IControls;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.HttpsURLConnection;

/**
 * The heart of the system app, in its main process: ties the server
 * connection, updates, kiosk, radio and battery management together.
 *
 * Files: settings.json {"version", "settings"} from the server; server.json,
 * see ServerAddress.
 */
abstract class KioskCore implements Agent.Device, Updates.Host {
    private static final String TAG = "Presto.Core";
    private static final int LOW_BATTERY_PCT = 5;
    private static final long IDLE_MS = 2 * 60_000;
    private static final boolean DEBUG = android.os.SystemProperties.getBoolean("ro.debuggable", false);
    private static volatile Core core;

    private final Context ctx;
    private final File dir;
    private final ServerAddress server;
    private final Identity id;
    final Updates updates;
    final Agent agent;
    final PowerManager power;
    private final ScheduledExecutorService guard = Executors.newSingleThreadScheduledExecutor();
    private volatile IControls controls;
    private volatile long usedAt = -IDLE_MS;
    private long settingsVersion;
    private JSONObject settings = new JSONObject();
    private int lowBatteryTicks; // guard thread

    static void start(Context c) {
        core = new Core(c);
        core.begin();
    }

    static Core get() { return core; }

    KioskCore(Context c) {
        ctx = c;
        dir = c.getFilesDir();
        power = c.getSystemService(PowerManager.class);
        id = new Identity(dir);
        server = serverAddress(c);
        JSONObject s = readJson("settings.json");
        if (s != null && s.optJSONObject("settings") != null) {
            settingsVersion = s.optLong("version");
            settings = s.optJSONObject("settings");
        }
        updates = new Updates(c, this);
        agent = new Agent(c, server, "root.crt", id, this);
    }

    void begin() {
        power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "presto:core").acquire(); // always plugged in
        try {
            Watchdog.rebootIfLooping(ctx);
        } catch (RuntimeException e) {
            Log.w(TAG, "crash loop check", e);
        }
        updates.start();
        agent.start();
        ctx.getSystemService(android.net.ConnectivityManager.class).registerDefaultNetworkCallback(
                new android.net.ConnectivityManager.NetworkCallback() {
                    @Override public void onAvailable(android.net.Network n) { agent.poke(); }
                });
        new Watchdog(ctx, agent::event).start();
        guard.scheduleWithFixedDelay(this::check, 0, 3, TimeUnit.SECONDS);
        Log.i(TAG, "started, server " + (server.get().isEmpty() ? "not set" : server.get()) + ", settings v" + settingsVersion);
    }

    private final SensorPolicy sensorPolicy = new SensorPolicy();
    private long batteryAt;

    private void check() {
        guarded("sensor policy", () -> {
            if (sensorPolicy.refresh(ctx)) tellControls();
        });
        guarded("kiosk", () -> Kiosk.keep(ctx, id.enrolled()));
        guarded("cell radio", () -> CellRadio.keepOff(ctx));
        long now = SystemClock.elapsedRealtime();
        if (now - batteryAt < 10_000 && batteryAt != 0) return;
        batteryAt = now;
        guarded("battery", this::checkBattery);
    }

    private static void guarded(String what, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            Log.w(TAG, what, e); // an exception would end the schedule
        }
    }

    /** Also for the setup screen, in its own process. */
    static ServerAddress serverAddress(Context c) {
        File d = c.getFilesDir();
        return new ServerAddress("Controls server", d, "ro.presto.server", "root.crt", new Identity(d));
    }

    private JSONObject readJson(String name) {
        try {
            return new JSONObject(new String(Files.readAllBytes(new File(dir, name).toPath()), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private void writeJson(String name, JSONObject j) throws IOException {
        File tmp = new File(dir, name + ".tmp");
        Files.write(tmp.toPath(), j.toString().getBytes(StandardCharsets.UTF_8));
        if (!tmp.renameTo(new File(dir, name))) throw new IOException("rename " + name);
    }

    /** Tells the server that something happened; false if there's no connection. */
    @Override
    public boolean event(String kind, String severity, JSONObject detail) { return agent.event(kind, severity, detail); }

    // ---------------------------------------------------------------- for the screens (SystemService)

    void attach(IControls c) throws RemoteException {
        c.asBinder().linkToDeath(() -> {
            if (controls != c) return;
            controls = null;
            bannerShown(""); // its screens went with it
        }, 0);
        controls = c;
        agent.statusSoon();
    }

    final void tellControls() {
        IControls c = controls;
        if (c == null) return;
        try {
            c.changed();
        } catch (RemoteException e) {
            // it reads everything again when it comes back
        }
    }

    synchronized String settingsJson() { return settings.toString(); }

    /** For notices that people near the phone must be able to see; "" for none. */
    String persistentBanner() {
        String warning = sensorPolicy.warning();
        if (!warning.isEmpty()) return warning;
        return DEBUG ? android.os.SystemProperties.get("debug.presto.banner", "") : "";
    }

    private String lastShown = "";

    synchronized void bannerShown(String text) {
        if (text == null) text = "";
        if (DEBUG && !text.equals(lastShown)) Log.i(TAG, "banner on screen: \"" + text + "\"");
        lastShown = text;
    }

    void inUse() { usedAt = SystemClock.elapsedRealtime(); }

    boolean approved() { return id.enrolled(); }

    private volatile Api controlsApi; // kept: a new one means a new TLS handshake

    /** What the controls app reaches on the server, over this app's identity: the lights and the favorites. */
    private JSONObject ask(String method, String path, String body) throws Exception {
        if (!id.enrolled()) throw new IllegalStateException("not approved yet");
        if (body != null && body.length() > 4096) throw new IllegalArgumentException("too long");
        try {
            Api api = controlsApi;
            if (api == null) controlsApi = api = new Api(ctx, server.get(), id);
            return api.call(method, path, body == null ? null : new JSONObject(body));
        } catch (Exception e) {
            controlsApi = null; // also after a certificate change
            throw e;
        }
    }

    String lights(String command) {
        try {
            return ask(command == null ? "GET" : "POST", "/v1/device/lights", command).toString();
        } catch (Exception e) {
            Log.w(TAG, "lights: " + e);
            return null;
        }
    }

    /** See ISystem.favorites. The server answers with the settings as they are after the change. */
    String favorites(String command) {
        try {
            if (command == null) throw new IllegalArgumentException("no command");
            JSONObject a = ask("POST", "/v1/device/favorites", command);
            applySettings(a.getLong("version"), a.getJSONObject("settings"));
            return "";
        } catch (Exception e) {
            Log.w(TAG, "favorites: " + e);
            return e instanceof java.io.IOException && Api.isConflict((java.io.IOException) e) ? "full" : "failed";
        }
    }

    // ---------------------------------------------------------------- for the server connection

    @Override
    public synchronized long settingsVersion() { return settingsVersion; }

    @Override
    public void applySettings(long version, JSONObject s) throws Exception {
        if (s == null) throw new IllegalArgumentException("settings must be an object");
        synchronized (this) {
            if (version <= settingsVersion) return;
            writeJson("settings.json", new JSONObject().put("version", version).put("settings", s));
            settingsVersion = version;
            settings = s;
        }
        Log.i(TAG, "settings v" + version);
        tellControls();
    }

    @Override
    public void installUpdateFromServer(JSONObject args) throws Exception { updates.request("base", args); }

    /** Anything this app doesn't know is for the controls app. */
    @Override
    public String message(String type, JSONObject body) {
        IControls c = controls;
        if (c == null) return "the controls app isn't running";
        try {
            return c.message(type, body.toString());
        } catch (RemoteException | RuntimeException e) {
            return "the controls app didn't answer"; // e could hold parts of the message
        }
    }

    @Override
    public JSONObject status() {
        JSONObject st = new JSONObject();
        try {
            StatFs fs = new StatFs(dir.getPath());
            st.put("storage", new JSONObject().put("free_bytes", fs.getAvailableBytes())
                    .put("total_bytes", fs.getTotalBytes()).put("floor_bytes", reservedBytes()));
            Intent b = battery();
            int state = b == null ? 0 : b.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
            st.put("power", new JSONObject().put("battery_pct", percent(b))
                    .put("charging", state == BatteryManager.BATTERY_STATUS_CHARGING)
                    .put("on_battery", !plugged(b))
                    .put("charge_limit_pct", android.os.SystemProperties.getInt("ro.presto.charge_limit", 0))
                    .put("temp_c", b == null ? 0 : b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0));
            float headroom = power.getThermalHeadroom(10);
            st.put("thermal", new JSONObject().put("status", power.getCurrentThermalStatus())
                    .put("headroom", Float.isNaN(headroom) ? 0 : headroom).putOpt("skin_c", skinTemp()));
            st.put("versions", new JSONObject().put("app", appVersion()).put("os", osBuild()));
            st.put("security", new JSONObject().put("oem_unlock_allowed", Kiosk.unlockAllowed(ctx)));
            st.put("cell_radio", CellRadio.status(ctx));
            if (updates.status() != null) st.put("update", updates.status());
            st.put("uptime_s", SystemClock.elapsedRealtime() / 1000);
            st.put("crashes_24h", Watchdog.crashes24h(ctx));
            appendStatus(st);
        } catch (Exception e) {
            Log.w(TAG, "status", e); // a part of it is better than none
        }
        return st;
    }

    /** The surface temperature, what Android's heat levels go by; null if unknown. Device owner only. */
    private Double skinTemp() {
        try {
            float max = Float.NaN;
            for (float t : ctx.getSystemService(HardwarePropertiesManager.class).getDeviceTemperatures(
                    HardwarePropertiesManager.DEVICE_TEMPERATURE_SKIN, HardwarePropertiesManager.TEMPERATURE_CURRENT)) {
                if (t > -40 && t < 150 && !(t <= max)) max = t;
            }
            return Float.isNaN(max) ? null : Math.round(max * 10) / 10.0;
        } catch (RuntimeException e) { // must never cost us the status
            Log.w(TAG, "surface temperature: " + e);
            return null;
        }
    }

    void appendStatus(JSONObject st) throws Exception {
        IControls c = controls;
        String more = c == null ? null : c.status();
        if (more != null) merge(st, new JSONObject(more));
    }

    /** Adds to the report, but never replaces what is already in it. */
    static void merge(JSONObject into, JSONObject more) throws JSONException {
        if (more == null) return;
        for (java.util.Iterator<String> it = more.keys(); it.hasNext(); ) {
            String k = it.next();
            if (!into.has(k)) into.put(k, more.get(k));
        }
    }

    @Override
    public String appVersion() {
        try {
            return String.valueOf(ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).getLongVersionCode());
        } catch (PackageManager.NameNotFoundException e) {
            return "unknown";
        }
    }

    @Override
    public String osBuild() { return Build.DISPLAY; }

    // ---------------------------------------------------------------- updates

    @Override
    public boolean idle() {
        Intent b = battery();
        long now = SystemClock.elapsedRealtime();
        return now > IDLE_MS && now - usedAt > IDLE_MS
                && !ctx.getSystemService(android.media.AudioManager.class).isMusicActive()
                && (plugged(b) || percent(b) >= 40);
    }

    final HttpsURLConnection openControlsUpdate(String updateId) throws Exception {
        String base = server.get();
        HttpsURLConnection c = (HttpsURLConnection) new URL(
                base.replaceAll("/+$", "") + "/v1/device/updates/" + updateId).openConnection();
        c.setSSLSocketFactory(new Api(ctx, base, id).socketFactory());
        return c;
    }

    @Override
    public void reboot(String why) {
        Log.i(TAG, "restarting for " + why);
        power.reboot(null);
        SystemClock.sleep(30_000);
    }

    // ---------------------------------------------------------------- battery

    private Intent battery() { return ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED)); }

    private static int percent(Intent b) {
        return b == null ? -1 : b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100
                / Math.max(1, b.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
    }

    private static boolean plugged(Intent b) { return b == null || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0; }

    /**
     * Shuts down cleanly at 5 %. When power returns the phone starts by
     * itself (ro.charger_mode_autoboot). Two checks in a row, 10 s apart, so
     * one odd reading does nothing.
     */
    private void checkBattery() {
        Intent b = battery();
        int pct = percent(b);
        boolean low = pct >= 0 && pct <= LOW_BATTERY_PCT && !plugged(b);
        lowBatteryTicks = low ? lowBatteryTicks + 1 : 0;
        if (lowBatteryTicks < 2) return;
        lowBatteryTicks = 0;
        Log.w(TAG, "battery at " + pct + " % without power: shutting down");
        try {
            agent.event("low_battery_shutdown", "critical", new JSONObject().put("battery_pct", pct));
        } catch (JSONException ignored) {
        }
        shutdownIfUnplugged();
    }

    void shutdownIfUnplugged() {
        if (!plugged(battery())) { // or power came back just now
            power.shutdown(false);
            SystemClock.sleep(60_000);
        }
    }
}
