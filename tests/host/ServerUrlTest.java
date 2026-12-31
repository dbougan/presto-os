package org.presto.system;

import java.io.IOException;
import java.util.Objects;

/** The server address someone types on the setup screen. */
public final class ServerUrlTest {
    private static int bad;

    private static void is(Object want, Object got, String what) {
        if (Objects.equals(want, got)) return;
        bad++;
        System.out.println("WRONG " + what + ": " + got + " instead of " + want);
    }

    public static void main(String[] a) {
        String[][] ok = {{"192.0.2.21", "https://192.0.2.21"}, {" 192.0.2.21 ", "https://192.0.2.21"},
                {"127.0.0.1:8443", "https://127.0.0.1:8443"}, {"https://192.0.2.21/", "https://192.0.2.21"},
                {"192.0.2.21:443", "https://192.0.2.21"}, {"Controls.Presto.Internal", "https://controls.presto.internal"},
                {"HTTPS://presto-1.lan:8443", "https://presto-1.lan:8443"}, {"presto", "https://presto"}};
        for (String[] t : ok) is(t[1], ServerUrl.clean(t[0]), t[0]);
        for (String t : new String[] {"", " ", "http://192.0.2.21", "192.0.2", "192.0.2.256", "192.0.2.21.5", "192.0.02.21",
                "1", "192.0.2.21/admin", "a b", "192.0.2.21:", "192.0.2.21:0", "192.0.2.21:65536", "name:x", "-a.lan", "a-.lan",
                "a..b", ".a", "a.", "user@host", "a\"b", "::1", "ä.lan", "x".repeat(64) + ".lan", "https://", "https://https://a"}) {
            is(null, ServerUrl.clean(t), "\"" + t + "\"");
        }
        is("192.0.2.21:8443", ServerUrl.shown("https://192.0.2.21:8443"), "shown");
        is("", ServerUrl.shown(""), "shown empty");
        is("This name wasn't found.", ServerUrl.why(new java.net.UnknownHostException("x")), "unknown name");
        is("No answer from this address.", ServerUrl.why(new java.net.SocketTimeoutException()), "timeout");
        is("No answer from this address.", ServerUrl.why(new java.net.ConnectException()), "refused");
        is("No answer from this address.", ServerUrl.why(new java.net.NoRouteToHostException()), "no route");
        is("No answer from this address.", ServerUrl.why(new java.net.SocketException("Connection reset")), "reset");
        is("No answer from this address.", ServerUrl.why(ssl(new java.io.EOFException("connection closed"))), "closed at once");
        is("The server's certificate is for another address.", ServerUrl.why(new javax.net.ssl.SSLPeerUnverifiedException("x")), "other name");
        is("This isn't one of our servers.", ServerUrl.why(new javax.net.ssl.SSLHandshakeException("x")), "handshake");
        is("This isn't one of our servers.", ServerUrl.why(ssl(new java.security.cert.CertPathValidatorException("Trust anchor not found"))), "other root");
        is("This phone's clock isn't set yet. Try again in a minute.", ServerUrl.why(ssl(new java.security.cert.CertPathValidatorException("x",
                new java.security.cert.CertificateNotYetValidException()))), "clock");
        is("No useful answer from this address.", ServerUrl.why(new IOException("HTTP 404")), "not ours, answers");
        System.out.println(bad == 0 ? "ServerUrl: ok" : bad + " wrong");
        if (bad > 0) System.exit(1);
    }

    private static Throwable ssl(Throwable cause) { return new javax.net.ssl.SSLHandshakeException("x").initCause(cause); }
}
