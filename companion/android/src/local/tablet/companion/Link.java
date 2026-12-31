package local.tablet.companion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.json.JSONException;
import org.json.JSONObject;

/** One authenticated request per connection to the ADB reverse mapping. */
final class Link {
    static final class Rejected extends IOException {
        final boolean expired;
        Rejected(JSONObject result) {
            super(result.optString("error"));
            expired = result.optBoolean("expired");
        }
    }

    // Only the PC certificate from the explicit ADB launch may receive the
    // pairing code, session token or audio request, even if a port is reused.
    static Socket socket(final String pin) throws GeneralSecurityException, IOException {
        return pinnedFactory(pin).createSocket();
    }

    static javax.net.ssl.SSLSocketFactory pinnedFactory(final String pin) throws GeneralSecurityException, IOException {
        if (pin == null || !pin.matches("[0-9a-f]{64}")) throw new IOException("Pair with the PC first.");
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[]{new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String auth)
                    throws CertificateException { throw new CertificateException("Client certificate"); }
            @Override public void checkServerTrusted(X509Certificate[] chain, String auth)
                    throws CertificateException {
                if (chain == null || chain.length == 0) throw new CertificateException("Missing PC certificate");
                try {
                    byte[] digest = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                    for (int i = 0; i < digest.length; i++) {
                        if ((digest[i] & 255) != Integer.parseInt(pin.substring(i*2, i*2+2), 16))
                            throw new CertificateException("The PC session has changed.");
                    }
                } catch (java.security.NoSuchAlgorithmException e) {
                    throw new CertificateException(e);
                }
            }
        }}, null);
        return context.getSocketFactory();
    }

    static JSONObject send(Socket socket, int port, String request) throws IOException, JSONException {
        if (port < 35000 || port >= 55000) throw new IOException("Connect from the PC first.");
        socket.connect(new InetSocketAddress("127.0.0.1", port), 2500);
        socket.setSoTimeout(5000);
        ((SSLSocket)socket).startHandshake();
        socket.setSoTimeout(request.endsWith(" status") || request.startsWith("pair ") ? 6000 : 50000);
        return exchange(socket, request);
    }

    static JSONObject exchange(Socket socket, String request) throws IOException, JSONException {
        socket.getOutputStream().write((request + "\n").getBytes(StandardCharsets.US_ASCII));
        return readReply(socket);
    }

    static JSONObject readReply(Socket socket) throws IOException, JSONException {
        InputStream input = socket.getInputStream();
        // Keep the first PCM bytes in the socket for AudioTrack.
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (line.size() < 8192) {
            int b = input.read();
            if (b == -1) break;
            if (b == '\n') {
                JSONObject result = new JSONObject(line.toString("UTF-8"));
                if (result.optBoolean("retry")) throw new IOException(result.optString("error"));
                if (result.has("error")) throw new Rejected(result);
                return result;
            }
            line.write(b);
        }
        throw new IOException("The PC link closed.");
    }

    private Link() {}
}
