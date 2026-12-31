package org.presto.system;

import android.content.ContentResolver;
import android.content.Context;
import android.os.SystemClock;
import android.provider.Settings;
import android.telephony.TelephonyManager;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * The cell radio stays off. The phone has no SIM, but with the radio on
 * it still gets emergency alerts (an AMBER Alert got through), and
 * the radio costs power and heat. This is not airplane mode: Wi-Fi and
 * Bluetooth are never touched.
 *
 * Two parts, both Android's own:
 * - enable_cellular_on_boot = 0, so telephony starts with the radio off on
 *   every boot, before this app runs (the framework overlay sets the same
 *   default for a fresh phone);
 * - a radio-off request for the "user" reason, which turns it off now.
 * Telephony keeps the request only until the next restart, so it's checked
 * again regularly.
 */
final class CellRadio {
    private static final String TAG = "Presto.Radio";
    private static final long RECHECK_MS = 60_000;
    /** Settings.Global.ENABLE_CELLULAR_ON_BOOT, which is hidden from apps. */
    private static final String CELLULAR_ON_BOOT = "enable_cellular_on_boot";
    private static long checkedAt;
    private static boolean done;
    private static String lastError;

    private CellRadio() {
    }

    /** Called every few seconds; does real work at most once a minute once settled. */
    static synchronized void keepOff(Context ctx) {
        long now = SystemClock.elapsedRealtime();
        if (done && now - checkedAt < RECHECK_MS) return;
        checkedAt = now;
        try {
            ContentResolver cr = ctx.getContentResolver();
            if (Settings.Global.getInt(cr, CELLULAR_ON_BOOT, 1) != 0) {
                Settings.Global.putInt(cr, CELLULAR_ON_BOOT, 0);
                Log.i(TAG, "cell radio off from boot on");
            }
            TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
            if (!tm.getRadioPowerOffReasons().contains(TelephonyManager.RADIO_POWER_REASON_USER)) {
                tm.requestRadioPowerOffForReason(TelephonyManager.RADIO_POWER_REASON_USER);
                Log.i(TAG, "cell radio off requested");
            }
            done = true;
            lastError = null;
        } catch (RuntimeException e) {
            // Telephony not up yet right after boot, or no radio: try again next time.
            done = false;
            String msg = String.valueOf(e);
            if (!msg.equals(lastError)) Log.w(TAG, "cell radio: " + msg);
            lastError = msg;
        }
    }

    /** For the status report: {"power": "off"|"on"|"unavailable"|"unknown", "off_requested": bool}. */
    static JSONObject status(Context ctx) throws JSONException {
        JSONObject o = new JSONObject();
        TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
        String power;
        try {
            switch (tm.getRadioPowerState()) {
                case TelephonyManager.RADIO_POWER_OFF: power = "off"; break;
                case TelephonyManager.RADIO_POWER_ON: power = "on"; break;
                default: power = "unavailable";
            }
        } catch (RuntimeException e) {
            power = "unknown";
        }
        o.put("power", power);
        try {
            o.put("off_requested",
                    tm.getRadioPowerOffReasons().contains(TelephonyManager.RADIO_POWER_REASON_USER));
        } catch (RuntimeException e) {
            o.put("off_requested", JSONObject.NULL);
        }
        if (lastError != null) o.put("error", lastError);
        return o;
    }
}
