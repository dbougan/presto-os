package org.presto.system;

import java.util.Locale;

/** What someone types as a server's address, and what to say when it doesn't answer. No Android in here. */
final class ServerUrl {
    private ServerUrl() {}

    /** "10.1.2.3", "name.example", either with ":port" or "https://": the base address. Null if it is none. */
    static String clean(String typed) {
        String s = typed.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("https://")) s = s.substring(8);
        if (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        int port = -1, colon = s.indexOf(':');
        if (colon >= 0) {
            String p = s.substring(colon + 1);
            if (!p.matches("[0-9]{1,5}")) return null;
            port = Integer.parseInt(p);
            if (port < 1 || port > 65535) return null;
            s = s.substring(0, colon);
        }
        if (s.length() > 253) return null;
        String[] parts = s.split("\\.", -1);
        for (String x : parts) if (!x.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")) return null;
        if (parts[parts.length - 1].matches("[0-9]+")) { // then it has to be an IP address
            if (parts.length != 4) return null;
            for (String x : parts) if (!x.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(x) > 255) return null;
        }
        return "https://" + s + (port < 0 || port == 443 ? "" : ":" + port);
    }

    /** The address as people type it. */
    static String shown(String url) { return url.startsWith("https://") ? url.substring(8) : url; }

    /** Why a server could not be used, for the person at the phone. */
    static String why(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.UnknownHostException) return "This name wasn't found.";
            if (t instanceof javax.net.ssl.SSLPeerUnverifiedException) return "The server's certificate is for another address.";
            if (t instanceof java.security.cert.CertificateNotYetValidException) return "This phone's clock isn't set yet. Try again in a minute.";
            if (t instanceof java.security.cert.CertificateExpiredException) return "The server's certificate has expired.";
            if (t instanceof java.security.cert.CertPathValidatorException && t.getCause() == null
                    || t instanceof java.security.cert.CertPathBuilderException) return "This isn't one of our servers.";
            // SocketException: refused, no route or dropped; EOF: closed before it said who it is (switched off behind a proxy)
            if (t instanceof java.net.SocketTimeoutException || t instanceof java.net.SocketException
                    || t instanceof java.io.EOFException) return "No answer from this address.";
        }
        if (e instanceof javax.net.ssl.SSLException) return "This isn't one of our servers.";
        return "No useful answer from this address.";
    }
}
