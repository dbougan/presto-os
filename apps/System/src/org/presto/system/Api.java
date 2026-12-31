package org.presto.system;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.util.Map;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

/**
 * HTTPS to the control server: TLS 1.3 only, trusting only the
 * pinned Presto root, presenting the device certificate once enrolled. The root is a file in
 * the app: root.crt or another name, and dev-root.crt in development builds.
 */
public final class Api {
    public final String base;
    private final SSLSocketFactory tls;

    /** Thrown for non-2xx answers; carries the protocol error code. */
    public static final class ApiException extends IOException {
        public final int status;
        public final String code;
        public final JSONObject body;

        ApiException(int status, String code, String msg, JSONObject body) {
            super("HTTP " + status + (code.isEmpty() ? "" : " " + code) + (msg.isEmpty() ? "" : ": " + msg));
            this.status = status;
            this.code = code;
            this.body = body;
        }
    }

    public Api(android.content.Context ctx, String base, Identity id) throws GeneralSecurityException, IOException {
        this(ctx, base, id, "root.crt");
    }

    public Api(android.content.Context ctx, String base, Identity id, String root) throws GeneralSecurityException, IOException {
        this.base = base.replaceAll("/+$", "");
        KeyStore roots = KeyStore.getInstance(KeyStore.getDefaultType());
        roots.load(null);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        for (String f : new String[] {root, "dev-root.crt"}) {
            try (InputStream in = ctx.getAssets().open(f)) {
                roots.setCertificateEntry(f, cf.generateCertificate(in));
            } catch (java.io.FileNotFoundException e) {
                // a development build has only the second, a production build only the first
            }
        }
        if (roots.size() == 0) throw new GeneralSecurityException("no server root in this build");
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(roots);
        KeyManager[] kms = id != null && id.enrolled() ? new KeyManager[] {id.keyManager()} : null;
        SSLContext ssl = SSLContext.getInstance("TLSv1.3");
        ssl.init(kms, tmf.getTrustManagers(), null);
        this.tls = ssl.getSocketFactory();
    }

    public SSLSocketFactory socketFactory() { return tls; }

    /** A JSON (or empty) request; returns the JSON answer, or an empty object. */
    public JSONObject call(String method, String path, JSONObject body) throws IOException {
        return send(method, path, body == null ? null : body.toString().getBytes(StandardCharsets.UTF_8),
                0, body == null ? 0 : -1, "application/json", null);
    }

    /**
     * The general form. len = -1 means "all of body"; contentType applies when
     * body is non-null.
     */
    public JSONObject send(String method, String path, byte[] body, int off, int len, String contentType,
            Map<String, String> headers) throws IOException {
        HttpsURLConnection c = (HttpsURLConnection) new URL(base + path).openConnection();
        try {
            c.setSSLSocketFactory(tls);
            c.setRequestMethod(method);
            c.setConnectTimeout(15_000);
            c.setReadTimeout(60_000);
            c.setUseCaches(false);
            if (headers != null) for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
            if (body != null) {
                int n = len < 0 ? body.length - off : len;
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(n);
                c.setRequestProperty("Content-Type", contentType);
                try (OutputStream o = c.getOutputStream()) {
                    o.write(body, off, n);
                }
            } else if (method.equals("POST") || method.equals("PUT")) {
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(0);
                c.getOutputStream().close();
            }
            int status = c.getResponseCode();
            InputStream in = status / 100 == 2 ? c.getInputStream() : c.getErrorStream();
            String text = in == null ? "" : readAll(in);
            JSONObject j;
            try {
                j = text.isEmpty() ? new JSONObject() : new JSONObject(text);
            } catch (JSONException e) {
                j = new JSONObject();
            }
            if (status / 100 != 2) {
                JSONObject err = j.optJSONObject("error");
                throw new ApiException(status, err == null ? "" : err.optString("code"),
                        err == null ? "" : err.optString("message"), j);
            }
            return j;
        } finally {
            c.disconnect();
        }
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            int total = 0;
            while ((n = i.read(b)) > 0 && total < (4 << 20)) {
                o.write(b, 0, n);
                total += n;
            }
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static boolean isConflict(IOException e) {
        return e instanceof ApiException && ((ApiException) e).status == HttpURLConnection.HTTP_CONFLICT;
    }
}
