package org.presto.system;

import android.app.Service;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;

import org.presto.api.IControls;
import org.presto.api.ISystem;

/** What the controls app may ask of this one. Runs in the main process. */
public final class SystemService extends Service {
    private final ISystem.Stub binder = new ISystem.Stub() {
        @Override
        public int version() { return VERSION; }

        @Override
        public void attach(IControls c) throws RemoteException {
            check();
            if (c != null) Core.get().attach(c);
        }

        @Override
        public String settings() {
            check();
            return Core.get().settingsJson();
        }

        @Override
        public String persistentBanner() {
            check();
            return Core.get().persistentBanner();
        }

        @Override
        public void bannerShown(String text) {
            check();
            Core.get().bannerShown(text);
        }

        @Override
        public void inUse() {
            check();
            Core.get().inUse();
        }

        @Override
        public boolean approved() {
            check();
            return Core.get().approved();
        }

        @Override
        public String lights(String command) {
            check();
            return Core.get().lights(command);
        }

        @Override
        public String favorites(String command) {
            check();
            return Core.get().favorites(command);
        }
    };

    /** Only this app and the controls app that came with the system. */
    private void check() {
        int uid = Binder.getCallingUid();
        if (uid == Process.myUid()) return;
        try {
            ApplicationInfo a = getPackageManager().getApplicationInfo(Kiosk.CONTROLS, 0);
            if (a.uid == uid && (a.flags & ApplicationInfo.FLAG_SYSTEM) != 0) return;
        } catch (PackageManager.NameNotFoundException e) {
            // not installed: then it can't be the caller
        }
        throw new SecurityException("not for you");
    }

    @Override
    public IBinder onBind(Intent i) { return binder; }
}
