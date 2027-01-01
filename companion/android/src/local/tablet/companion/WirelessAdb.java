package local.tablet.companion;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;
import com.tananaev.adblib.AdbProtocol;
import io.github.muntashirakon.adb.WirelessPairing;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.security.spec.*;
import java.util.Arrays;
import java.util.Date;
import javax.net.ssl.*;
import javax.security.auth.x500.X500Principal;
import org.bouncycastle.x509.X509V3CertificateGenerator;
import org.conscrypt.Conscrypt;

/** Android Wireless debugging. Pairing is a separate, one-shot TLS service. */
final class WirelessAdb {
    private static final byte[] STLS = AdbProtocol.generateMessage(0x534c5453, 0x01000000, 0, null);

    static int port(String value) throws IOException {
        if (value.matches("[0-9]{4,5}")) {
            int p = Integer.parseInt(value);
            if (p >= 1024 && p <= 65535) return p;
        }
        throw new IOException("Enter a port from 1024 to 65535.");
    }

    static boolean validCode(String code) { return code.matches("[0-9]{6}"); }

    private static SharedPreferences peers(Context c) {
        return c.getSharedPreferences("wirelessAdb", Context.MODE_PRIVATE);
    }

    static boolean pinned(Context c, String address) {
        return !peers(c).getString(address, "").isEmpty();
    }

    static boolean paired(Context c, String address) { return peers(c).contains(address); }

    static void pair(Context c, InetAddress address, int port, byte[] code) throws Exception {
        try (Socket socket = new Socket()) {
            ShareNetwork.connect(c, socket, address, port, 5000);
            byte[] key = LocalAdb.identity(c).getAdbPublicKeyPayload();
            String publicKey = new String(key, StandardCharsets.US_ASCII).split(" ")[0] + " cpyshare@android\0";
            try (SSLSocket tls = tls(c, socket, true, null)) {
                WirelessPairing.pair(tls, code, publicKey.getBytes(StandardCharsets.US_ASCII));
                // Android's pairing server and adbd have different, ephemeral certificates.
                peers(c).edit().putString(address.getHostAddress(), "").apply();
            }
        } finally { Arrays.fill(code, (byte)0); }
    }

    @SuppressWarnings("deprecation")
    static KeyManager[] keys(Context c) throws Exception {
        // Both transports must identify as the same client, including after app updates.
        File dir = c.getNoBackupFilesDir();
        KeyFactory factory = KeyFactory.getInstance("RSA");
        PrivateKey key = factory.generatePrivate(new PKCS8EncodedKeySpec(
                Files.readAllBytes(new File(dir, "tv-adb.key").toPath())));
        PublicKey pub = factory.generatePublic(new X509EncodedKeySpec(
                Files.readAllBytes(new File(dir, "tv-adb.pub").toPath())));
        X509V3CertificateGenerator cert = new X509V3CertificateGenerator();
        X500Principal name = new X500Principal("CN=cpyshare");
        cert.setSubjectDN(name);
        cert.setIssuerDN(name);
        cert.setSerialNumber(java.math.BigInteger.ONE);
        cert.setNotBefore(new Date(0));
        cert.setNotAfter(new Date(4102444800000L));
        cert.setPublicKey(pub);
        cert.setSignatureAlgorithm("SHA256withRSA");
        X509Certificate certificate = cert.generate(key);
        // adbd identifies clients by their RSA public key. Its issuer hints
        // need not match the subject of our self-signed client certificate.
        return new KeyManager[]{new X509ExtendedKeyManager() {
            public String[] getClientAliases(String type, Principal[] issuers) {
                return "RSA".equals(type) ? new String[]{"adb"} : null;
            }
            public String chooseClientAlias(String[] types, Principal[] issuers, Socket socket) {
                return Arrays.asList(types).contains("RSA") ? "adb" : null;
            }
            public String chooseEngineClientAlias(String[] types, Principal[] issuers, SSLEngine engine) {
                return chooseClientAlias(types, issuers, null);
            }
            public String[] getServerAliases(String type, Principal[] issuers) { return null; }
            public String chooseServerAlias(String type, Principal[] issuers, Socket socket) { return null; }
            public PrivateKey getPrivateKey(String alias) { return "adb".equals(alias) ? key : null; }
            public X509Certificate[] getCertificateChain(String alias) {
                return "adb".equals(alias) ? new X509Certificate[]{certificate} : null;
            }
        }};
    }

    private static String pin(X509Certificate cert) throws CertificateException {
        try {
            return Base64.encodeToString(MessageDigest.getInstance("SHA-256")
                    .digest(cert.getPublicKey().getEncoded()), Base64.NO_WRAP);
        } catch (GeneralSecurityException error) { throw new CertificateException(error); }
    }

    enum Failure {
        CHANGED("device key changed", "Device identity changed. Verify the device and address before pairing again."),
        REJECTED("client certificate rejected", "Check that cpyshare is still listed in Wireless debugging on the device."),
        CERTIFICATE("certificate verification failed", "Could not verify the device certificate. Check the device identity."),
        INTERRUPTED("handshake interrupted", "Wireless debugging interrupted. Retry the connection."),
        OTHER("TLS handshake failed", "Secure connection failed. Check the Wireless debugging port and retry.");

        final String label, message;
        Failure(String label, String message) { this.label = label; this.message = message; }
    }

    static final class ChangedKey extends CertificateException {}

    // Do not log provider messages: they may contain addresses or certificate data.
    static Failure classify(Throwable error) {
        Failure result = Failure.OTHER;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ChangedKey) return Failure.CHANGED;
            if (cause instanceof CertificateException || cause instanceof SSLPeerUnverifiedException)
                return Failure.CERTIFICATE;
            String message = String.valueOf(cause.getMessage()).toLowerCase(java.util.Locale.ROOT);
            if (message.contains("alert bad certificate") || message.contains("alert unknown ca")
                    || message.contains("alert certificate required") || message.contains("alert access denied"))
                return Failure.REJECTED;
            if (cause instanceof EOFException || cause instanceof SocketTimeoutException
                    || message.contains("connection reset") || message.contains("unexpected eof")
                    || message.contains("connection closed by peer") || message.contains("peer closed connection"))
                result = Failure.INTERRUPTED;
        }
        return result;
    }

    private static SSLSocket tls(Context c, Socket socket, boolean pairing, String expected) throws Exception {
        socket.setSoTimeout(12000);
        socket.setTcpNoDelay(true);
        // Android presents self-signed certificates. Pairing authenticates the
        // channel via SPAKE2. Pin adbd's separate key on the first connection.
        X509TrustManager trust = new X509TrustManager() {
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
                throw new CertificateException("Client only");
            }
            public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing certificate");
                if (!pairing && !expected.isEmpty() && !expected.equals(pin(chain[0]))) {
                    AppLog.event(c, "Wireless ADB · device key changed · blocked");
                    throw new ChangedKey();
                }
            }
        };
        SSLContext context = pairing ? SSLContext.getInstance("TLSv1.3", Conscrypt.newProvider())
                : SSLContext.getInstance("TLSv1.3");
        context.init(keys(c), new TrustManager[]{trust}, null);
        SSLSocket tls = (SSLSocket)context.getSocketFactory().createSocket(
                socket, socket.getInetAddress().getHostAddress(), socket.getPort(), true);
        tls.setEnabledProtocols(new String[]{"TLSv1.3"});
        tls.setSoTimeout(12000);
        tls.startHandshake();
        return tls;
    }

    static void negotiate(Socket socket) throws IOException {
        OutputStream out = socket.getOutputStream();
        out.write(LocalAdb.hello());
        out.flush();
        byte[] response = new byte[STLS.length];
        new DataInputStream(socket.getInputStream()).readFully(response);
        if (!Arrays.equals(response, STLS)) throw new IOException("Wireless debugging required");
        out.write(STLS);
        out.flush();
    }

    static final class InterruptedReply extends IOException {
        InterruptedReply(IOException cause) { super("Interrupted ADB reply", cause); }
    }

    static byte[] readReply(InputStream input, boolean verified) throws IOException {
        byte[] command = new byte[4];
        try {
            new DataInputStream(input).readFully(command);
        } catch (IOException failure) {
            if (verified && classify(failure) == Failure.INTERRUPTED) throw new InterruptedReply(failure);
            throw failure;
        }
        if (!Arrays.equals(command, new byte[]{'C','N','X','N'})) throw new IOException("ADB authorization failed");
        return command;
    }

    static Socket upgrade(Context c, Socket socket) throws Exception {
        String address = socket.getInetAddress().getHostAddress();
        String expected = peers(c).getString(address, null);
        AppLog.event(c, "Wireless ADB · " + (expected == null ? "no pairing record"
                : expected.isEmpty() ? "paired · awaiting first connection" : "saved device key loaded"));
        if (expected == null) throw new IOException("Pair first");
        socket.setSoTimeout(12000);
        negotiate(socket);
        SSLSocket tls;
        try {
            tls = tls(c, socket, false, expected);
        } catch (IOException failure) {
            AppLog.event(c, "Wireless ADB · " + classify(failure).label);
            throw failure;
        }
        AppLog.event(c, expected.isEmpty() ? "Wireless ADB · TLS established" : "Wireless ADB · saved device key verified");
        byte[] command = readReply(tls.getInputStream(), !expected.isEmpty());
        if (expected.isEmpty()) {
            String actual = pin((X509Certificate)tls.getSession().getPeerCertificates()[0]);
            peers(c).edit().putString(address, actual).apply();
            AppLog.event(c, "Wireless ADB · device key saved");
        }
        return new LocalAdb.Transport(tls, command);
    }
}
