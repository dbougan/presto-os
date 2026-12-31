package org.presto.system;

import android.content.Context;
import android.os.UpdateEngine;

import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

/** The kiosk. Only the enrolled server may supply an update. */
public final class Core extends KioskCore {
    Core(Context c) { super(c); }

    static void setupServers(Context c, List<ServerAddress> servers) {
        servers.add(serverAddress(c));
    }

    static String approvalCode(Context c) throws Exception {
        return new Identity(c.getFilesDir()).id().substring(0, 8);
    }

    @Override
    public boolean acceptsSource(String name) { return "base".equals(name); }

    @Override
    public Updates.Source source(String name) {
        return acceptsSource(name) ? this::openControlsUpdate : null;
    }

    @Override
    public long reservedBytes() { return 0; }

    @Override
    public int awaitResult(UpdateEngine engine, LinkedBlockingQueue<Integer> result) throws InterruptedException {
        return result.take();
    }
}
