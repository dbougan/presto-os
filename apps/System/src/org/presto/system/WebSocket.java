package org.presto.system;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;

/**
 * A minimal RFC 6455 client over the mTLS socket: sends text, receives
 * messages, ping/pong, close. Enough for the control channel,
 * without a library. One reader thread; writes are synchronized.
 */
public final class WebSocket implements AutoCloseable {
    public static final int TEXT = 1;
    private static final int BINARY = 2, CLOSE = 8, PING = 9, PONG = 10;
    private static final int MAX_MESSAGE = 8 << 20;

    private final SSLSocket sock;
    private final DataInputStream in;
    private final OutputStream out;
    private final SecureRandom rnd = new SecureRandom();
    private volatile boolean closed;

    /** One received message. */
    public static final class Message {
        public final int type;
        public final byte[] data;

        Message(int type, byte[] data) {
            this.type = type;
            this.data = data;
        }

        public String text() { return new String(data, StandardCharsets.UTF_8); }
    }

    /** Opens wss://host[:port]/path with the API's TLS settings. */
    public static WebSocket connect(Api api, String path) throws IOException {
        URI u = URI.create(api.base + path);
        String host = u.getHost();
        int port = u.getPort() < 0 ? 443 : u.getPort();
        SSLSocket s = (SSLSocket) api.socketFactory().createSocket();
        try {
            s.connect(new InetSocketAddress(host, port), 15_000);
            s.setSoTimeout(60_000); // the server pings every 20 s
            s.startHandshake();
            HostnameVerifier hv = HttpsURLConnection.getDefaultHostnameVerifier();
            if (!hv.verify(host, s.getSession())) throw new IOException("server certificate doesn't match " + host);
            return new WebSocket(s, host, port, u.getRawPath());
        } catch (IOException e) {
            s.close();
            throw e;
        }
    }

    private WebSocket(SSLSocket s, String host, int port, String path) throws IOException {
        this.sock = s;
        this.out = s.getOutputStream();
        InputStream raw = new BufferedInputStream(s.getInputStream());
        byte[] k = new byte[16];
        rnd.nextBytes(k);
        String key = Base64.getEncoder().encodeToString(k);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + host + (port == 443 ? "" : ":" + port) + "\r\n"
                + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        String status = readLine(raw);
        if (!status.startsWith("HTTP/1.1 101")) {
            StringBuilder rest = new StringBuilder();
            String l;
            while (!(l = readLine(raw)).isEmpty()) rest.append(l).append('\n');
            throw new IOException("websocket upgrade refused: " + status);
        }
        String accept = null;
        String l;
        while (!(l = readLine(raw)).isEmpty()) {
            int c = l.indexOf(':');
            if (c > 0 && l.substring(0, c).trim().equalsIgnoreCase("Sec-WebSocket-Accept")) accept = l.substring(c + 1).trim();
        }
        String want;
        try {
            want = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            throw new IOException(e);
        }
        if (!want.equals(accept)) throw new IOException("bad Sec-WebSocket-Accept");
        this.in = new DataInputStream(raw);
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') b.append((char) c);
            if (b.length() > 8192) throw new IOException("header line too long");
        }
        if (c == -1) throw new EOFException("connection closed during upgrade");
        return b.toString();
    }

    public void sendText(String s) throws IOException { send(TEXT, s.getBytes(StandardCharsets.UTF_8)); }

    private synchronized void send(int op, byte[] payload) throws IOException {
        if (closed) throw new IOException("websocket closed");
        ByteArrayOutputStream f = new ByteArrayOutputStream(payload.length + 14);
        f.write(0x80 | op);
        int n = payload.length;
        if (n < 126) {
            f.write(0x80 | n);
        } else if (n < 65536) {
            f.write(0x80 | 126);
            f.write(n >> 8);
            f.write(n);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int) ((long) n >> (8 * i)));
        }
        byte[] mask = new byte[4];
        rnd.nextBytes(mask);
        f.write(mask, 0, 4);
        byte[] m = new byte[n];
        for (int i = 0; i < n; i++) m[i] = (byte) (payload[i] ^ mask[i & 3]);
        f.write(m, 0, n);
        out.write(f.toByteArray());
        out.flush();
    }

    /** Blocks for the next data message; answers pings. Throws when closed. */
    public Message receive() throws IOException {
        ByteArrayOutputStream msg = null;
        int msgType = 0;
        while (true) {
            int b0 = in.readUnsignedByte();
            int b1 = in.readUnsignedByte();
            boolean fin = (b0 & 0x80) != 0;
            int op = b0 & 0x0f;
            long len = b1 & 0x7f;
            if (len == 126) len = in.readUnsignedShort();
            else if (len == 127) len = in.readLong();
            if ((b1 & 0x80) != 0) throw new IOException("server frames must not be masked");
            if (len > MAX_MESSAGE) throw new IOException("frame too large: " + len);
            byte[] p = new byte[(int) len];
            in.readFully(p);
            switch (op) {
                case PING:
                    send(PONG, p);
                    continue;
                case PONG:
                    continue;
                case CLOSE:
                    try {
                        send(CLOSE, p.length >= 2 ? new byte[] {p[0], p[1]} : new byte[0]);
                    } catch (IOException ignored) {
                    }
                    close();
                    throw new EOFException("websocket closed by server"
                            + (p.length >= 2 ? " (" + (((p[0] & 0xff) << 8) | (p[1] & 0xff)) + ")" : ""));
                case 0: // continuation
                    if (msg == null) throw new IOException("unexpected continuation");
                    msg.write(p, 0, p.length);
                    break;
                case TEXT:
                case BINARY:
                    msg = new ByteArrayOutputStream();
                    msgType = op;
                    msg.write(p, 0, p.length);
                    break;
                default:
                    throw new IOException("unknown opcode " + op);
            }
            if (msg.size() > MAX_MESSAGE) throw new IOException("message too large");
            if (fin) return new Message(msgType, msg.toByteArray());
        }
    }

    @Override
    public void close() {
        if (closed) return;
        closed = true;
        try {
            sock.close();
        } catch (IOException ignored) {
        }
    }
}
