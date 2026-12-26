package local.tablet.companion;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;

/** A one-receiver TLS endpoint. A new key and invitation are generated per request. */
final class AudioServer implements Closeable {
    private static final String ALIAS = "cpyshare.live.audio";
    private final SSLServerSocket listener;
    private final byte[] expected;
    final String invite;
    private volatile Socket peer;
    private final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);

    private static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) text.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return text.toString();
    }

    private static final class ServerKey extends X509ExtendedKeyManager {
        final PrivateKey key;
        final X509Certificate certificate;
        ServerKey() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(ALIAS,
                    KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512).build());
            key = generator.generateKeyPair().getPrivate();
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            certificate = (X509Certificate)store.getCertificate(ALIAS);
        }
        public String[] getClientAliases(String t, Principal[] p) { return null; }
        public String chooseClientAlias(String[] t, Principal[] p, Socket s) { return null; }
        public String[] getServerAliases(String t, Principal[] p) {
            return "EC".equals(t) ? new String[]{ALIAS} : null;
        }
        public String chooseServerAlias(String t, Principal[] p, Socket s) {
            return "EC".equals(t) ? ALIAS : null;
        }
        public String chooseEngineServerAlias(String t, Principal[] p, SSLEngine e) {
            return chooseServerAlias(t, p, null);
        }
        public PrivateKey getPrivateKey(String alias) { return ALIAS.equals(alias) ? key : null; }
        public X509Certificate[] getCertificateChain(String alias) {
            return ALIAS.equals(alias) ? new X509Certificate[]{certificate} : null;
        }
    }

    AudioServer(InetAddress local) throws Exception {
        ServerKey key = new ServerKey();
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{key}, null, null);
        String pin = hex(MessageDigest.getInstance("SHA-256").digest(key.certificate.getEncoded()));
        byte[] secret = new byte[16];
        new SecureRandom().nextBytes(secret);
        expected = ("cpy1 " + hex(secret) + "\n").getBytes(StandardCharsets.US_ASCII);
        listener = (SSLServerSocket)context.getServerSocketFactory().createServerSocket(0, 1, local);
        invite = "cpy1/" + local.getHostAddress() + "/" + listener.getLocalPort() + "/" + pin + "/" + hex(secret);
    }

    Socket accept() throws IOException {
        for (int tries = 0; tries < 5 && System.nanoTime() < deadline; tries++) {
            listener.setSoTimeout((int)Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            Socket socket = listener.accept();
            peer = socket;
            try {
                socket.setSoTimeout(3500);
                socket.setTcpNoDelay(true);
                byte[] answer = new byte[expected.length];
                new DataInputStream(socket.getInputStream()).readFully(answer);
                if (MessageDigest.isEqual(answer, expected) && System.nanoTime() < deadline) {
                    listener.close();
                    return socket;
                }
            } catch (IOException ignored) { }
            socket.close();
        }
        throw new IOException("Invite expired.");
    }

    public void close() {
        try { listener.close(); } catch (IOException ignored) { }
        Socket socket = peer;
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }
}
