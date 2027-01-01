package local.tablet.companion;

import android.content.Context;
import com.tananaev.adblib.AdbConnection;
import com.tananaev.adblib.AdbStream;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import javax.net.ssl.*;

/** Single-use authenticated H.264 channel. Only encrypted ADB carries the ticket. */
class TcpVideo implements Closeable {
    private final Socket raw = new Socket();
    private SSLSocket tls;
    private AdbStream process;

    DataInputStream open(Context app, AdbConnection adb, Socket control, String id) throws Exception {
        String path = "/data/local/tmp/cpyshare-video-relay-" + id + ".jar";
        LocalAdb.upload(app, adb, path, "media.jar");
        AudioServer.ServerKey key = new AudioServer.ServerKey("cpyshare.video.relay", false, false);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(new KeyManager[]{key}, null, null);
        String pin = AudioServer.hex(MessageDigest.getInstance("SHA-256").digest(key.certificate.getEncoded()));
        byte[] ticket = new byte[32];
        new SecureRandom().nextBytes(ticket);
        process = adb.open("exec:trap 'rm -f " + path + "' EXIT; chmod 400 " + path
                + " && CLASSPATH=" + path + " app_process / local.tablet.companion.TcpVideoRelay "
                + id + " 2>/dev/null");
        process.write((pin + "\n").getBytes(StandardCharsets.US_ASCII));
        process.write(ticket);
        int port = new DataInputStream(LocalAdb.reader(process, null)).readInt();
        if (port < 1024 || port > 65535) throw new IOException("Invalid video port");
        InetAddress host = control.getInetAddress();
        // Negotiate window scaling during the initial TCP handshake.
        try { raw.setReceiveBufferSize(TcpVideoRelay.SOCKET_BYTES); }
        catch (SocketException ignored) { /* Keep the system default. */ }
        raw.connect(new InetSocketAddress(host, port), 1800);
        raw.setTcpNoDelay(true);
        tls = (SSLSocket)context.getSocketFactory().createSocket(raw, host.getHostAddress(), port, true);
        tls.setUseClientMode(false);
        tls.setSoTimeout(3500);
        tls.startHandshake();
        DataInputStream data = new DataInputStream(new BufferedInputStream(tls.getInputStream(), TcpVideoRelay.BURST_BYTES));
        byte[] answer = new byte[ticket.length];
        data.readFully(answer);
        if (!MessageDigest.isEqual(answer, ticket)) throw new IOException("Invalid video ticket");
        tls.getOutputStream().write(1);
        int sendBytes = data.readInt();
        AppLog.event(app, "TCP video · sendBufferBytes=" + sendBytes
                + " · receiveBufferBytes=" + raw.getReceiveBufferSize());
        if (data.read() != 1) throw new IOException("Capture unavailable");
        return data;
    }

    void ready() throws IOException { tls.setSoTimeout(0); }

    void cancel() {
        try { raw.close(); } catch (IOException ignored) {}
    }

    public void close() {
        cancel();
        if (tls != null) try { tls.close(); } catch (IOException ignored) {}
        if (process != null) try { process.close(); } catch (IOException ignored) {}
    }
}
