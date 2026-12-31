package org.presto.system;

import java.security.SecureRandom;

/** Message IDs: 12 hex ms + 20 random hex (they sort by time). */
public final class Ids {
    private static final SecureRandom RND = new SecureRandom();

    private Ids() {}

    public static String newUlid() {
        StringBuilder b = new StringBuilder(32);
        b.append(String.format("%012x", System.currentTimeMillis() & 0xffffffffffffL));
        byte[] r = new byte[10];
        RND.nextBytes(r);
        for (byte x : r) b.append(String.format("%02x", x & 0xff));
        return b.toString();
    }
}
