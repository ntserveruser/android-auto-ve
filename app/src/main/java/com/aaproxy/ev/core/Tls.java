package com.aaproxy.ev.core;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

/** TLS 1.2 en mémoire : les enregistrements circulent dans les trames Android Auto. */
final class Tls {
    private final SSLEngine engine;
    private byte[] pending = new byte[0];
    private final ByteBuffer plain;
    private final ByteBuffer cipher;

    Tls(SSLContext ctx, boolean client) {
        engine = ctx.createSSLEngine();
        engine.setUseClientMode(client);
        engine.setEnabledProtocols(new String[] {"TLSv1.2"});
        // Les anciens écrans ne proposent parfois que TLS_RSA_WITH_AES_128_CBC_SHA.
        List<String> suites = new ArrayList<>();
        for (String s : engine.getSupportedCipherSuites()) {
            if (s.contains("_RSA_WITH_AES_")) suites.add(s);
        }
        engine.setEnabledCipherSuites(suites.toArray(new String[0]));
        plain = ByteBuffer.allocate(engine.getSession().getApplicationBufferSize() + 1024);
        cipher = ByteBuffer.allocate(engine.getSession().getPacketBufferSize() + 1024);
    }

    String suite() { return engine.getSession().getCipherSuite(); }

    boolean handshaking() {
        SSLEngineResult.HandshakeStatus s = engine.getHandshakeStatus();
        return s != SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
                && s != SSLEngineResult.HandshakeStatus.FINISHED;
    }

    void begin() throws IOException { engine.beginHandshake(); }

    /** Avance la négociation avec les octets reçus et renvoie ceux à envoyer. */
    byte[] handshake(byte[] received) throws IOException {
        append(received);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            switch (engine.getHandshakeStatus()) {
                case NEED_TASK:
                    for (Runnable r; (r = engine.getDelegatedTask()) != null; ) r.run();
                    break;
                case NEED_WRAP:
                    wrap(ByteBuffer.allocate(0), out);
                    break;
                case NEED_UNWRAP:
                    if (!unwrap(null)) return out.toByteArray();
                    break;
                default:
                    return out.toByteArray();
            }
        }
    }

    /** Appelé sous le verrou d'écriture du pair (un seul émetteur à la fois). */
    byte[] encrypt(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 64);
        ByteBuffer src = ByteBuffer.wrap(data);
        while (src.hasRemaining()) wrap(src, out);
        return out.toByteArray();
    }

    /** Appelé uniquement par le fil de lecture du pair. */
    byte[] decrypt(byte[] data) throws IOException {
        append(data);
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length);
        while (unwrap(out)) { /* plusieurs enregistrements possibles par trame */ }
        return out.toByteArray();
    }

    private void append(byte[] data) {
        int n = pending.length;
        pending = Arrays.copyOf(pending, n + data.length);
        System.arraycopy(data, 0, pending, n, data.length);
    }

    private void wrap(ByteBuffer src, ByteArrayOutputStream out) throws IOException {
        cipher.clear();
        SSLEngineResult r = engine.wrap(src, cipher);
        if (r.getStatus() != SSLEngineResult.Status.OK) throw new IOException("TLS wrap : " + r.getStatus());
        out.write(cipher.array(), 0, cipher.position());
    }

    private boolean unwrap(ByteArrayOutputStream out) throws IOException {
        if (pending.length == 0) return false;
        ByteBuffer src = ByteBuffer.wrap(pending);
        plain.clear();
        SSLEngineResult r = engine.unwrap(src, plain);
        switch (r.getStatus()) {
            case OK: break;
            case BUFFER_UNDERFLOW: return false;
            default: throw new IOException("TLS unwrap : " + r.getStatus());
        }
        pending = Arrays.copyOfRange(pending, src.position(), pending.length);
        if (out != null) out.write(plain.array(), 0, plain.position());
        return r.bytesConsumed() > 0 || r.bytesProduced() > 0;
    }

    static SSLContext context(byte[] certPem, byte[] keyPem) throws Exception {
        java.util.Collection<? extends java.security.cert.Certificate> certs =
                CertificateFactory.getInstance("X.509").generateCertificates(new ByteArrayInputStream(certPem));
        X509Certificate[] chain = certs.toArray(new X509Certificate[0]);
        if (chain.length == 0) throw new IllegalArgumentException("certificat PEM absent");
        String b64 = new String(keyPem, StandardCharsets.US_ASCII)
                .replaceAll("-----[^-]+-----", "").replaceAll("\\s", "");
        PrivateKey key = KeyFactory.getInstance("RSA")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(b64)));
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(new KeyManager[] {new FixedKey(chain, key)}, new TrustManager[] {new AcceptPeer()}, null);
        return ctx;
    }

    /** Présente toujours le même certificat, sans filtrage par émetteur. */
    private static final class FixedKey extends X509ExtendedKeyManager {
        private final X509Certificate[] chain;
        private final PrivateKey key;

        FixedKey(X509Certificate[] chain, PrivateKey key) {
            this.chain = chain;
            this.key = key;
        }

        private static String pick(String... types) {
            return Arrays.asList(types).contains("RSA") ? "aa" : null;
        }

        @Override public String[] getClientAliases(String t, Principal[] i) { return new String[] {"aa"}; }
        @Override public String[] getServerAliases(String t, Principal[] i) { return new String[] {"aa"}; }
        @Override public String chooseClientAlias(String[] t, Principal[] i, Socket s) { return pick(t); }
        @Override public String chooseServerAlias(String t, Principal[] i, Socket s) { return pick(t); }
        @Override public String chooseEngineClientAlias(String[] t, Principal[] i, SSLEngine e) { return pick(t); }
        @Override public String chooseEngineServerAlias(String t, Principal[] i, SSLEngine e) { return pick(t); }
        @Override public X509Certificate[] getCertificateChain(String a) { return chain; }
        @Override public PrivateKey getPrivateKey(String a) { return key; }
    }

    /**
     * Pas de validation du pair, comme aa-proxy-rs : les deux liaisons sont physiques ou locales
     * (câble USB, 127.0.0.1) et les certificats AA (X.509 v1) échouent à la validation standard.
     */
    private static final class AcceptPeer extends X509ExtendedTrustManager {
        @Override public void checkClientTrusted(X509Certificate[] c, String a) throws CertificateException {}
        @Override public void checkServerTrusted(X509Certificate[] c, String a) throws CertificateException {}
        @Override public void checkClientTrusted(X509Certificate[] c, String a, Socket s) {}
        @Override public void checkServerTrusted(X509Certificate[] c, String a, Socket s) {}
        @Override public void checkClientTrusted(X509Certificate[] c, String a, SSLEngine e) {}
        @Override public void checkServerTrusted(X509Certificate[] c, String a, SSLEngine e) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
