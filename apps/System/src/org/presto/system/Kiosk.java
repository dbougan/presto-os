package org.presto.system;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.admin.DeviceAdminReceiver;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.UserManager;
import android.util.Log;

/**
 * Keeps the phone in our screens through lock task
 * mode, which needs this app to be the device owner. The controls app may use
 * it too; its home screen is the phone's home once the phone is approved, and
 * until then it's the setup screen. OEM unlocking stays allowed.
 */
public final class Kiosk extends DeviceAdminReceiver {
    private static final String TAG = "Presto.Kiosk";
    static final String CONTROLS = "org.presto.controls";
    private static boolean configured;
    private static ComponentName home;

    /** Regularly, from the main process: on the very first start we become device owner only once Android is up. */
    static synchronized void keep(Context c, boolean approved) {
        DevicePolicyManager dpm = c.getSystemService(DevicePolicyManager.class);
        if (!dpm.isDeviceOwnerApp(c.getPackageName())) return;
        if (!configured) configure(c, dpm);
        ComponentName want = approved ? controlsHome(c) : null;
        if (want == null) want = new ComponentName(c, SetupActivity.class);
        if (want.equals(home)) return;
        ComponentName admin = new ComponentName(c, Kiosk.class);
        IntentFilter f = new IntentFilter(Intent.ACTION_MAIN);
        f.addCategory(Intent.CATEGORY_HOME);
        f.addCategory(Intent.CATEGORY_DEFAULT);
        dpm.clearPackagePersistentPreferredActivities(admin, c.getPackageName());
        dpm.clearPackagePersistentPreferredActivities(admin, CONTROLS);
        dpm.addPersistentPreferredActivity(admin, f, want);
        home = want;
        Log.i(TAG, "home is " + want.flattenToShortString());
    }

    /** The controls app's home screen; null if it isn't there. */
    static ComponentName controlsHome(Context c) {
        android.content.pm.ResolveInfo r = c.getPackageManager().resolveActivity(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).setPackage(CONTROLS), 0);
        return r == null || r.activityInfo == null ? null : new ComponentName(r.activityInfo.packageName, r.activityInfo.name);
    }

    /** Called when our own screen comes to the front. False if it can't lock yet. */
    static boolean enter(Activity a) {
        if (!a.getSystemService(DevicePolicyManager.class).isLockTaskPermitted(a.getPackageName())) return false;
        try {
            ActivityManager am = a.getSystemService(ActivityManager.class);
            if (am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_LOCKED) a.startLockTask();
        } catch (RuntimeException e) {
            Log.e(TAG, "kiosk lock failed", e); // a usable screen beats a crash loop
        }
        return true;
    }

    private static void configure(Context c, DevicePolicyManager dpm) {
        ComponentName admin = new ComponentName(c, Kiosk.class);
        dpm.setLockTaskPackages(admin, new String[] {c.getPackageName(), CONTROLS});
        dpm.setLockTaskFeatures(admin, DevicePolicyManager.LOCK_TASK_FEATURE_NONE);
        dpm.addUserRestriction(admin, UserManager.DISALLOW_SAFE_BOOT);
        // The bootloader must stay unlockable, or a locked phone whose system
        // doesn't start is lost. Forbidding a factory reset switches that off for good,
        // so it isn't forbidden: the kiosk has no screen that offers one.
        dpm.clearUserRestriction(admin, UserManager.DISALLOW_FACTORY_RESET);
        allowUnlocking(c);
        dpm.addUserRestriction(admin, UserManager.DISALLOW_SYSTEM_ERROR_DIALOGS);
        dpm.setKeyguardDisabled(admin, true);
        // The installation's time zone, from site.conf; development builds have none.
        // Refused while the zone is automatic, the default on a fresh phone; without
        // a SIM nothing would ever set it.
        String zone = android.os.SystemProperties.get("ro.presto.time_zone", "");
        if (!zone.isEmpty()) {
            dpm.setAutoTimeZoneEnabled(admin, false);
            if (!dpm.setTimeZone(admin, zone)) Log.w(TAG, "time zone not set: " + zone);
        }
        // Off on a fresh phone, and without the setup wizard nobody turns it on.
        android.net.wifi.WifiManager wifi = c.getSystemService(android.net.wifi.WifiManager.class);
        if (!wifi.isWifiEnabled() && !wifi.setWifiEnabled(true)) Log.w(TAG, "Wi-Fi not turned on");
        // The USB port only charges. Not on development builds, which need adb.
        if (!android.os.SystemProperties.getBoolean("ro.debuggable", false) && dpm.canUsbDataSignalingBeDisabled()) {
            dpm.setUsbDataSignalingEnabled(false);
        }
        configured = true;
        Log.i(TAG, "configured");
    }

    /** At every start, in case anything switched it off. The server shows the state. */
    private static void allowUnlocking(Context c) {
        try {
            android.service.oemlock.OemLockManager m = c.getSystemService(android.service.oemlock.OemLockManager.class);
            if (!m.isOemUnlockAllowedByUser()) m.setOemUnlockAllowedByUser(true);
        } catch (RuntimeException e) {
            Log.e(TAG, "unlocking not allowed", e);
        }
    }

    /** May the bootloader be unlocked? JSONObject.NULL if unknown. */
    static Object unlockAllowed(Context c) {
        try {
            return c.getSystemService(android.service.oemlock.OemLockManager.class).isOemUnlockAllowedByUser();
        } catch (RuntimeException e) {
            return org.json.JSONObject.NULL;
        }
    }
}
