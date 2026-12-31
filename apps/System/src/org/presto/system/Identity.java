package org.presto.system;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.security.keystore.StrongBoxUnavailableException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.X509ExtendedKeyManager;

/**
 * The device identity: an EC P-256 key that never
 * leaves the Android Keystore, and the certificate chain the server issued
 * for it ({@code identity.crt} in the app's files directory).
 */
public final class Identity {
    private final File dir;
    private final String alias = "presto-device";

    public Identity(File dir) { this.dir = dir; }

    File chainFile() { return new File(dir, "identity.crt"); }

    File requestFile() { return new File(dir, "request.json"); }

    private static KeyStore keystore() throws GeneralSecurityException, IOException {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        return ks;
    }

    /** Creates the key if there isn't one yet. */
    public void ensureKey() throws GeneralSecurityException, IOException {
        if (keystore().containsAlias(alias)) return;
        try {
            generate(alias, true);
        } catch (StrongBoxUnavailableException e) { // the emulator has none
            generate(alias, false);
        }
    }

    /** In the separate security chip if strongBox (it only knows SHA-256), else in the main processor's secure area. */
    private static void generate(String alias, boolean strongBox) throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
        g.initialize(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256)
                .setIsStrongBoxBacked(strongBox)
                .build());
        g.generateKeyPair();
    }

    PrivateKey privateKey() throws GeneralSecurityException, IOException {
        return (PrivateKey) keystore().getKey(alias, null);
    }

    PublicKey publicKey() throws GeneralSecurityException, IOException {
        return keystore().getCertificate(alias).getPublicKey();
    }

    /** protocol.IdentityID: the first 16 bytes of SHA-256(SPKI), hex. */
    public String id() throws GeneralSecurityException, IOException {
        byte[] h = MessageDigest.getInstance("SHA-256").digest(publicKey().getEncoded());
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < 16; i++) b.append(String.format("%02x", h[i] & 0xff));
        return b.toString();
    }

    public boolean enrolled() { return chainFile().isFile(); }

    /** Signs a SHA-256 digest with the key. */
    public byte[] sign(byte[] digest) throws GeneralSecurityException, IOException {
        if (digest == null || digest.length != 32) throw new IllegalArgumentException("only SHA-256 digests");
        Signature s = Signature.getInstance("NONEwithECDSA");
        s.initSign(privateKey());
        s.update(digest);
        return s.sign();
    }

    public List<X509Certificate> chain() throws GeneralSecurityException, IOException {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> cs = cf.generateCertificates(
                new ByteArrayInputStream(Files.readAllBytes(chainFile().toPath())));
        List<X509Certificate> out = new ArrayList<>();
        for (Certificate c : cs) out.add((X509Certificate) c);
        return out;
    }

    void saveChain(String pem) throws IOException {
        File tmp = new File(dir, "identity.crt.tmp");
        Files.write(tmp.toPath(), pem.getBytes(StandardCharsets.US_ASCII));
        if (!tmp.renameTo(chainFile())) throw new IOException("rename identity.crt");
    }

    // ---------------------------------------------------------------- CSR (PKCS #10, hand-built DER)

    /** A PEM CSR for the keystore key, subject CN=name. The server sets everything else. */
    String csrPem(String name) throws GeneralSecurityException, IOException {
        byte[] subject = seq(set(seq(cat(oid(new int[] {2, 5, 4, 3}), tlv(0x0c, name.getBytes(StandardCharsets.UTF_8))))));
        byte[] info = seq(cat(tlv(0x02, new byte[] {0}), subject, publicKey().getEncoded(), new byte[] {(byte) 0xa0, 0}));
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(privateKey());
        s.update(info);
        byte[] sig = s.sign();
        byte[] alg = seq(oid(new int[] {1, 2, 840, 10045, 4, 3, 2}));
        byte[] bits = new byte[sig.length + 1];
        System.arraycopy(sig, 0, bits, 1, sig.length);
        byte[] der = seq(cat(info, alg, tlv(0x03, bits)));
        return "-----BEGIN CERTIFICATE REQUEST-----\n"
                + Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(der)
                + "\n-----END CERTIFICATE REQUEST-----\n";
    }

    static byte[] tlv(int tag, byte[] v) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(tag);
        int n = v.length;
        if (n < 0x80) {
            o.write(n);
        } else if (n < 0x100) {
            o.write(0x81);
            o.write(n);
        } else if (n < 0x10000) {
            o.write(0x82);
            o.write(n >> 8);
            o.write(n);
        } else {
            o.write(0x83);
            o.write(n >> 16);
            o.write(n >> 8);
            o.write(n);
        }
        o.write(v, 0, v.length);
        return o.toByteArray();
    }

    static byte[] seq(byte[] v) { return tlv(0x30, v); }

    static byte[] set(byte[] v) { return tlv(0x31, v); }

    static byte[] cat(byte[]... parts) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (byte[] p : parts) o.write(p, 0, p.length);
        return o.toByteArray();
    }

    static byte[] oid(int[] arcs) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(arcs[0] * 40 + arcs[1]);
        for (int i = 2; i < arcs.length; i++) {
            int a = arcs[i];
            int n = 0;
            byte[] tmp = new byte[5];
            do {
                tmp[n++] = (byte) (a & 0x7f);
                a >>>= 7;
            } while (a != 0);
            for (int j = n - 1; j >= 0; j--) o.write(tmp[j] | (j > 0 ? 0x80 : 0));
        }
        return tlv(0x06, o.toByteArray());
    }

    // ---------------------------------------------------------------- TLS client key

    /** Presents the keystore key and the issued chain for mTLS. */
    X509ExtendedKeyManager keyManager() throws GeneralSecurityException, IOException {
        final PrivateKey key = privateKey();
        final X509Certificate[] chain = chain().toArray(new X509Certificate[0]);
        return new X509ExtendedKeyManager() {
            @Override public String chooseClientAlias(String[] types, Principal[] issuers, Socket s) { return alias; }
            @Override public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine e) { return alias; }
            @Override public X509Certificate[] getCertificateChain(String a) { return chain; }
            @Override public PrivateKey getPrivateKey(String a) { return key; }
            @Override public String[] getClientAliases(String t, Principal[] i) { return new String[] {alias}; }
            @Override public String[] getServerAliases(String t, Principal[] i) { return null; }
            @Override public String chooseServerAlias(String t, Principal[] i, Socket s) { return null; }
        };
    }
}
