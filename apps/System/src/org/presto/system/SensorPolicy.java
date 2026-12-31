package org.presto.system;

import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.media.AudioManager;
import android.os.SystemClock;
import android.os.UserManager;
import android.util.Log;

/** Local device-owner policy. No server or enrollment dependency. */
final class SensorPolicy {
    private static final String TAG = "Presto.Sensors";
    private static final String MIC = UserManager.DISALLOW_UNMUTE_MICROPHONE;
    private static final long RECHECK_MS = 30_000;

    private volatile String warning = "Checking camera and microphone policy";
    private long nextCheck;
    private boolean cameraApplied;
    private boolean micApplied;

    String warning() { return warning; }

    /** Called by the existing guard thread. Returns true when the banner changes. */
    boolean refresh(Context c) {
        long now = SystemClock.elapsedRealtime();
        if (now < nextCheck) return false;
        String message = "Camera and microphone policy unverified";
        try {
            DevicePolicyManager dpm = c.getSystemService(DevicePolicyManager.class);
            if (dpm.isDeviceOwnerApp(c.getPackageName())) {
                ComponentName admin = new ComponentName(c, Kiosk.class);
                // Try both even if one fails. A policy write can take time to take effect.
                boolean camera = checkCamera(dpm, admin);
                boolean mic = checkMic(c, dpm, admin);
                if (camera && mic) message = "";
                else if (camera) message = "Microphone mute unverified";
                else if (mic) message = "Camera block unverified";
            } else {
                cameraApplied = micApplied = false;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot check device ownership", e);
        }
        // While unconfirmed, retry on the next guard tick (about three seconds).
        nextCheck = message.isEmpty() ? now + RECHECK_MS : 0;
        if (message.equals(warning)) return false;
        warning = message;
        if (message.isEmpty()) Log.i(TAG, "Camera policy and microphone mute confirmed");
        else Log.w(TAG, message);
        return true;
    }

    private boolean checkCamera(DevicePolicyManager dpm, ComponentName admin) {
        try {
            if (!cameraApplied || !dpm.getCameraDisabled(admin)) {
                dpm.setCameraDisabled(admin, true);
                cameraApplied = true;
            }
            return dpm.getCameraDisabled(admin) && dpm.getCameraDisabled(null);
        } catch (RuntimeException e) {
            cameraApplied = false;
            Log.w(TAG, "Cannot confirm camera policy", e);
            return false;
        }
    }

    private boolean checkMic(Context c, DevicePolicyManager dpm, ComponentName admin) {
        try {
            UserManager users = c.getSystemService(UserManager.class);
            if (!micApplied || !users.hasUserRestriction(MIC)) {
                dpm.addUserRestriction(admin, MIC);
                micApplied = true;
            }
            return users.hasUserRestriction(MIC)
                    && c.getSystemService(AudioManager.class).isMicrophoneMute();
        } catch (RuntimeException e) {
            micApplied = false;
            Log.w(TAG, "Cannot confirm microphone policy", e);
            return false;
        }
    }
}
