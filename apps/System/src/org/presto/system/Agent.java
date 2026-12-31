package org.presto.system;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The connection to the server: asks for approval once,
 * renews the certificate in time, then keeps the control channel open:
 * hello → welcome, status every 30 s, requests answered with acks,
 * reconnect with backoff. The device keeps working offline; the channel
 * only reports and takes orders.
 */
public final class Agent {
    private static final String TAG = "Presto.Agent";
    public static final int PROTOCOL = 1;
    private static final long STATUS_EVERY_S = 30;
    private static final long DAY_MS = 24 * 3600_000L;
    private static final int RENEW_DAYS = 60;
    private long renewTried;

    /** What the agent needs from the rest of the app. */
    public interface Device {
        long settingsVersion();

        /** Validates and applies; throws IllegalArgumentException to refuse. */
        void applySettings(long version, JSONObject settings) throws Exception;

        /** Queues an update from the server; throws to refuse it. */
        void installUpdateFromServer(JSONObject args) throws Exception;

        /** Any other message. Null when handled, else why not. */
        String message(String type, JSONObject body);

        JSONObject status();

        String appVersion();

        String osBuild();

        /** Adds to the first message of a connection. */
        default void hello(JSONObject hello) throws Exception {}

        /** The server's answer to it; its settings are dealt with already. */
        default void welcome(JSONObject body) throws Exception {}
    }

    private volatile String state = "idle", lastError;

    private final Context ctx;
    private final ServerAddress address;
    private volatile String server = ""; // what address says; only this thread changes it
    private final String root;
    private final Device dev;
    private final Identity id;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final Object wake = new Object();
    private volatile boolean running = true;
    private volatile WebSocket ws;
    private final java.util.concurrent.atomic.AtomicBoolean statusDue = new java.util.concurrent.atomic.AtomicBoolean();
    private Thread thread;

    /** root: the file with the server's root certificate, see Api. */
    public Agent(Context ctx, ServerAddress address, String root, Identity id, Device dev) {
        this.ctx = ctx;
        this.address = address;
        this.root = root;
        this.id = id;
        this.dev = dev;
    }

    public void start() {
        thread = new Thread(this::loop, "agent");
        thread.start();
    }

    public void stop() {
        running = false;
        WebSocket w = ws;
        if (w != null) w.close();
        timer.shutdownNow();
    }

    private void loop() {
        long backoff = 1000;
        while (running) {
            server = address.get();
            if (server.isEmpty()) { // nobody has entered it on the setup screen yet
                state = "no server set";
                pause(2_000);
                continue;
            }
            try {
                id.ensureKey();
                if (!id.enrolled()) {
                    enroll();
                    continue;
                }
                renewIfDue();
            } catch (Exception e) {
                lastError = String.valueOf(e);
                Log.w(TAG, "approval: " + e);
                pause(backoff);
                backoff = Math.min(backoff * 2, 60_000);
                continue;
            }
            ScheduledFuture<?> statusTask = null;
            long connectedAt = 0;
            try {
                state = "connecting";
                Api api = new Api(ctx, server, id, root);
                ws = WebSocket.connect(api, "/v1/device/channel");
                connectedAt = System.currentTimeMillis();
                JSONObject hello = new JSONObject()
                        .put("protocol", PROTOCOL)
                        .put("app_version", dev.appVersion())
                        .put("os_build", dev.osBuild())
                        .put("settings_version", dev.settingsVersion())
                        .put("uptime_s", android.os.SystemClock.elapsedRealtime() / 1000)
                        .put("capabilities", new org.json.JSONArray());
                dev.hello(hello);
                send("hello", hello);
                state = "connected";
                lastError = null;
                Log.i(TAG, "channel open");
                statusTask = timer.scheduleWithFixedDelay(this::sendStatus, 1, STATUS_EVERY_S, TimeUnit.SECONDS);
                while (running) {
                    WebSocket.Message m = ws.receive();
                    if (m.type == WebSocket.TEXT) handle(new JSONObject(m.text()));
                }
            } catch (Exception e) {
                if (!running) break;
                lastError = String.valueOf(e);
                Log.w(TAG, "channel: " + e);
            } finally {
                if (statusTask != null) statusTask.cancel(false);
                WebSocket w = ws;
                ws = null;
                if (w != null) w.close();
            }
            // A connection that lasted a while resets the backoff (CTL: reconnect fast after a blip).
            if (connectedAt > 0 && System.currentTimeMillis() - connectedAt > 60_000) backoff = 1000;
            state = "reconnecting in " + backoff / 1000 + " s";
            pause(backoff);
            backoff = Math.min(backoff * 2, 60_000);
        }
        state = "stopped";
    }

    // ---------------------------------------------------------------- approval

    private void enroll() throws Exception {
        Api api = new Api(ctx, server, null, root);
        File f = id.requestFile();
        JSONObject req = f.isFile() ? new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)) : null;
        if (req == null) {
            req = api.call("POST", "/v1/enroll", new JSONObject().put("kind", "device").put("csr", id.csrPem(Build.MODEL))
                    .put("info", new JSONObject().put("name", Build.MODEL).put("model", Build.MODEL).put("build", Build.DISPLAY)));
            Files.write(f.toPath(), req.toString().getBytes(StandardCharsets.UTF_8));
            Log.i(TAG, "asked for approval as " + req.optString("id"));
        }
        state = "waiting for approval";
        while (running) {
            if (!server.equals(address.get())) { // corrected on the setup screen
                f.delete();
                return;
            }
            JSONObject a;
            try {
                a = api.call("GET", "/v1/enroll/" + req.optString("request_id"), null);
            } catch (Api.ApiException e) {
                if (e.status != 404) throw e;
                f.delete(); // expired or unknown: start over
                pause(5_000);
                return;
            }
            switch (a.optString("state")) {
                case "approved":
                    id.saveChain(a.optString("chain"));
                    f.delete();
                    Log.i(TAG, "approved as " + id.id());
                    return;
                case "rejected":
                    f.delete();
                    Log.w(TAG, "rejected; asking again in 10 minutes");
                    state = "rejected";
                    for (long until = System.currentTimeMillis() + 600_000; running && server.equals(address.get())
                            && System.currentTimeMillis() < until; ) pause(5_000);
                    return;
                default:
                    pause(5_000);
            }
        }
    }

    /** From 60 days before it ends, at most one try a day. */
    private void renewIfDue() {
        long now = System.currentTimeMillis();
        if (now - renewTried < DAY_MS) return;
        try {
            long left = id.chain().get(0).getNotAfter().getTime() - now;
            // Development builds: setprop debug.presto.renew_days 9999 makes it due now.
            long days = android.os.SystemProperties.getBoolean("ro.debuggable", false)
                    ? android.os.SystemProperties.getInt("debug.presto.renew_days", RENEW_DAYS) : RENEW_DAYS;
            if (left > days * DAY_MS) return;
            renewTried = now;
            JSONObject a = new Api(ctx, server, id, root).call("POST", "/v1/renew",
                    new JSONObject().put("csr", id.csrPem(Build.MODEL)));
            id.saveChain(a.getString("chain"));
            Log.i(TAG, "certificate renewed, it had " + left / DAY_MS + " days left");
        } catch (Exception e) {
            Log.w(TAG, "certificate not renewed: " + e); // the old one still works
        }
    }

    // ----------------------------------------------------------------

    private void pause(long ms) {
        try {
            synchronized (wake) {
                wake.wait(ms);
            }
        } catch (InterruptedException ignored) {
        }
    }

    /** The network is back: don't sit out the rest of the pause. */
    public void poke() {
        synchronized (wake) {
            wake.notifyAll();
        }
    }

    private void handle(JSONObject env) throws Exception {
        String type = env.optString("type");
        String ref = env.optString("id");
        JSONObject body = env.optJSONObject("body");
        if (body == null) body = new JSONObject();
        switch (type) {
            case "welcome": {
                JSONObject s = body.optJSONObject("settings");
                if (s != null) {
                    try {
                        dev.applySettings(s.optLong("version"), s.optJSONObject("settings"));
                    } catch (Exception e) {
                        Log.w(TAG, "settings in welcome refused: " + e);
                        event("settings_rejected", "warning", new JSONObject().put("error", String.valueOf(e)));
                    }
                }
                try {
                    dev.welcome(body);
                } catch (Exception e) {
                    Log.w(TAG, "welcome: " + e);
                }
                sendStatus();
                break;
            }
            case "settings.set":
                try {
                    dev.applySettings(body.optLong("version"), body.optJSONObject("settings"));
                    ack(ref, null);
                } catch (Exception e) {
                    ack(ref, String.valueOf(e.getMessage()));
                }
                break;
            case "command":
                try {
                    if (!body.optString("name").equals("install_update")) {
                        throw new IllegalArgumentException("unknown command " + body.optString("name"));
                    }
                    dev.installUpdateFromServer(body.getJSONObject("args"));
                    ack(ref, null);
                } catch (Exception e) {
                    ack(ref, String.valueOf(e.getMessage()));
                }
                sendStatus();
                break;
            default:
                if (type.equals("ack")) break;
                String why;
                try {
                    why = dev.message(type, body);
                } catch (RuntimeException e) {
                    why = "not handled";
                }
                if (!ref.isEmpty()) ack(ref, why);
                sendStatus();
        }
    }

    private void ack(String ref, String error) throws Exception {
        JSONObject a = new JSONObject().put("ref", ref).put("ok", error == null);
        if (error != null) a.put("error", new JSONObject().put("code", "bad_request").put("message", error));
        send("ack", a);
    }

    /** For the log and the status report. */
    public String state() { return lastError == null ? state : state + " (" + lastError + ")"; }

    /** Sends an event if connected, else returns false; events while offline are dropped (status carries the state). */
    public boolean event(String kind, String severity, JSONObject detail) {
        try {
            JSONObject b = new JSONObject().put("kind", kind).put("severity", severity);
            if (detail != null) b.put("detail", detail);
            send("event", b);
            return true;
        } catch (Exception e) {
            Log.w(TAG, "event " + kind + " not sent: " + e);
            return false;
        }
    }

    /** Reports a change right away; changes within a moment go out as one status. */
    public void statusSoon() {
        if (ws == null || !statusDue.compareAndSet(false, true)) return; // a new connection starts with one
        try {
            timer.schedule(() -> {
                statusDue.set(false);
                sendStatus();
            }, 100, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Shutting down.
        }
    }

    private void sendStatus() {
        try {
            send("status", dev.status());
        } catch (Exception e) {
            Log.w(TAG, "status not sent: " + e);
        }
    }

    private void send(String type, JSONObject body) throws Exception {
        WebSocket w = ws;
        if (w == null) throw new java.io.IOException("not connected");
        JSONObject env = new JSONObject().put("type", type).put("id", Ids.newUlid()).put("ts", iso(System.currentTimeMillis()))
                .put("body", body);
        w.sendText(env.toString());
    }

    public static String iso(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
        f.setTimeZone(TimeZone.getTimeZone("UTC"));
        return f.format(new Date(ms));
    }
}
