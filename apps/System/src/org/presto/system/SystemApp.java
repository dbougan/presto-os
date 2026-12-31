package org.presto.system;

import android.app.Application;

/** Persistent: Android starts this process at boot and again right after a crash. */
public final class SystemApp extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        boolean main = getPackageName().equals(getProcessName());
        Watchdog.saveTraces(this, main ? "main" : "ui");
        if (main) Core.start(this);
        else Watchdog.guardMain(this);
    }
}
