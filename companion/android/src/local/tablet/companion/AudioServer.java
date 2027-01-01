package local.tablet.companion;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.*;

/** A one-receiver TLS endpoint. One-time invites and explicitly saved peers use separate keys. */
final class AudioServer implements Closeable {
    private static final String ALIAS = "cpyshare.live.audio";
    private final SSLServerSocket listener;
    private final byte[] expected;
    final String invite;
    private volatile Socket peer;
    private final long deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2);

    static String hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) text.append(String.format(java.util.Locale.ROOT, "%02x", b & 255));
        return text.toString();
    }

    static final class ServerKey extends X509ExtendedKeyManager {
        final PrivateKey key;
        final X509Certificate certificate;
        ServerKey(String name, boolean remember, boolean reconnect) throws Exception {
            KeyStore store = KeyStore.getInstance("AndroidKeyStore");
            store.load(null);
            if (remember && store.containsAlias(name)) {
                key = (PrivateKey)store.getKey(name, null);
                certificate = (X509Certificate)store.getCertificate(name);
                return;
            }
            if (reconnect) throw new IOException("Missing saved key");
            KeyPairGenerator generator = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
            generator.initialize(new KeyGenParameterSpec.Builder(name,
                    KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                    .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512).build());
            key = generator.generateKeyPair().getPrivate();
            certificate = (X509Certificate)store.getCertificate(name);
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

    AudioServer(InetAddress local, int minutes, AudioInvite saved) throws Exception {
        this(local, minutes, saved, minutes != 0 || saved != null ? ALIAS + ".saved" : ALIAS);
    }

    static AudioServer screen(InetAddress local) throws Exception {
        return new AudioServer(local, 0, null, "cpyshare.live.screen");
    }

    static AudioServer relay(InetAddress local, int slot) throws Exception {
        if (slot < 0 || slot > 1 || !AudioInvite.allowed(local)) throw new IOException("Invalid relay");
        // Separate aliases keep simultaneous handshakes and saved pairings independent.
        return new AudioServer(local, 0, null, ALIAS + ".relay." + slot);
    }

    private AudioServer(InetAddress local, int minutes, AudioInvite saved, String alias) throws Exception {
        if (minutes != 0) AudioPair.label(minutes);
        ServerKey key = new ServerKey(alias, minutes != 0 || saved != null, saved != null);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{key}, null, null);
        String pin = hex(MessageDigest.getInstance("SHA-256").digest(key.certificate.getEncoded()));
        if (saved != null && (!saved.address.equals(local) || !saved.pin.equals(pin)))
            throw new IOException("Address or key changed");
        listener = (SSLServerSocket)context.getServerSocketFactory().createServerSocket();
        try {
            listener.setReuseAddress(true);
            try { listener.setReceiveBufferSize(TcpAudioRelay.SOCKET_BYTES); }
            catch (java.net.SocketException ignored) { /* System default. */ }
            listener.bind(new InetSocketAddress(local, saved == null ? 0 : saved.port), 1);
            if (saved != null) {
                invite = "";
                expected = saved.request();
            } else {
                byte[] secret = new byte[16];
                new SecureRandom().nextBytes(secret);
                invite = (minutes == 0 ? "cpy1/" : "cpy2/" + minutes + "/")
                        + local.getHostAddress() + "/" + listener.getLocalPort() + "/" + pin + "/" + hex(secret);
                expected = new AudioInvite(invite).request();
            }
        } catch (IOException error) {
            listener.close();
            throw error;
        }
    }

    Socket accept() throws IOException { return accept(false); }

    Socket accept(boolean remote) throws IOException {
        return accept(remote, null, deadline);
    }

    boolean microphone;
    String relayStage = "waiting for callback";

    Socket acceptRelay(InetAddress expectedHost) throws IOException {
        return accept(false, expectedHost, System.nanoTime() + TimeUnit.SECONDS.toNanos(7));
    }

    private Socket accept(boolean remote, InetAddress expectedHost, long deadline) throws IOException {
        for (int tries = 0; tries < 5 && System.nanoTime() < deadline; tries++) {
            listener.setSoTimeout((int)Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            Socket socket = listener.accept();
            peer = socket;
            try {
                if (expectedHost == null) {
                    SSLSocket tls = (SSLSocket)socket;
                    AudioControl.offer(tls, remote, false);
                    if (microphone) {
                        SSLParameters params = tls.getSSLParameters();
                        java.util.List<String> protocols = new java.util.ArrayList<>(java.util.Arrays.asList(params.getApplicationProtocols()));
                        protocols.add(MicLink.PCM);
                        protocols.add(MicLink.OPUS);
                        params.setApplicationProtocols(protocols.toArray(new String[0]));
                        tls.setSSLParameters(params);
                    }
                }
                else if (!expectedHost.equals(socket.getInetAddress())) {
                    relayStage = "unexpected source address";
                    socket.close();
                    continue;
                }
                if (expectedHost != null) relayStage = "callback TLS";
                socket.setSoTimeout(3500);
                TcpAudioRelay.tune(socket);
                socket.setTcpNoDelay(true);
                byte[] answer = new byte[expected.length];
                new DataInputStream(socket.getInputStream()).readFully(answer);
                if (expectedHost != null) relayStage = "callback ticket";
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
