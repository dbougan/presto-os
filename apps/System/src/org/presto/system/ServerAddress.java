package org.presto.system;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/**
 * Where a server is. Entered on the setup screen, with the build's address
 * filled in, and kept in server.json next to the identity for that server.
 * Can't be changed any more once that server has approved the phone. Used
 * by the main process and by the setup screen's, which only share the file.
 */
public final class ServerAddress {
    /** What the setup screen calls it, e.g. "Controls server". */
    public final String label;
    private final File file;
    private final String property, root;
    private final Identity id;

    /** property: the system property with the build's address; root: see Api. */
    public ServerAddress(String label, File dir, String property, String root, Identity id) {
        this.label = label;
        this.file = new File(dir, "server.json");
        this.property = property;
        this.root = root;
        this.id = id;
    }

    /** The address to use; "" until someone has confirmed one. */
    public String get() {
        String s = saved();
        return s.isEmpty() && id.enrolled() ? built() : s;
    }

    /** To fill in on the setup screen. */
    String suggested() {
        String s = saved();
        return s.isEmpty() ? built() : s;
    }

    /** Approved: from now on it stays as it is. */
    boolean locked() { return id.enrolled(); }

    private String built() { return android.os.SystemProperties.get(property, ""); }

    private String saved() {
        try {
            return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)).optString("server");
        } catch (Exception e) {
            return "";
        }
    }

    /** Asks the server there whether it is one of ours: null, or what is wrong. Waits for the network. */
    String check(Context c, String url) {
        try {
            new Api(c, url, null, root).call("GET", "/v1/health", null);
            return null;
        } catch (Exception e) {
            Log.w("Presto.Setup", label + " " + url + ": " + e);
            return ServerUrl.why(e);
        }
    }

    /** The main process sees it by itself and asks that server for approval. */
    void save(String url) throws IOException {
        if (locked()) throw new IOException("approved already");
        if (url.equals(saved())) return;
        File tmp = new File(file.getPath() + ".new");
        Files.write(tmp.toPath(), ("{\"server\":\"" + url + "\"}").getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
    }
}
