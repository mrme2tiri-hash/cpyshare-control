package local.tablet.companion;

import android.net.LocalSocket;
import java.io.*;
import java.net.*;
import javax.net.ssl.SSLSocket;

/** Runs under app_process. TCP goes toward the source, but the viewer owns
 * the Android Keystore certificate, so the source initiates TLS. */
public final class TcpVideoRelay {
    static final int SOCKET_BYTES = 16 * 1024 * 1024;
    static final int BURST_BYTES = 1024 * 1024;

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !args[0].matches("[0-9a-f]{8}")) return;
        DataInputStream adb = new DataInputStream(new FileInputStream(FileDescriptor.in));
        String pin = TcpAudioRelay.readInvite(adb);
        byte[] ticket = new byte[32];
        adb.readFully(ticket);
        try (ServerSocket listener = new ServerSocket(0, 1)) {
            DataOutputStream reply = new DataOutputStream(new FileOutputStream(FileDescriptor.out));
            reply.writeInt(listener.getLocalPort());
            reply.flush();
            listener.setSoTimeout(5000);
            try (Socket raw = listener.accept();
                 SSLSocket tls = (SSLSocket)Link.pinnedFactory(pin).createSocket(raw,
                         raw.getInetAddress().getHostAddress(), raw.getPort(), true)) {
                listener.close();
                try { raw.setSendBufferSize(SOCKET_BYTES); }
                catch (SocketException ignored) { /* Keep the system default. */ }
                tls.setUseClientMode(true);
                tls.setTcpNoDelay(true);
                tls.setSoTimeout(5000);
                tls.startHandshake();
                OutputStream out = tls.getOutputStream();
                out.write(ticket);
                if (tls.getInputStream().read() != 1) return;
                try (LocalSocket video = TcpAudioRelay.capture(args[0])) {
                    new DataOutputStream(out).writeInt(raw.getSendBufferSize());
                    out.write(1); // Only now may ADB take the second (control) socket.
                    // Drain bursts in larger reads, without waiting to fill a buffer.
                    InputStream frames = video.getInputStream();
                    byte[] buffer = new byte[BURST_BYTES];
                    int count;
                    while ((count = frames.read(buffer)) != -1) out.write(buffer, 0, count);
                }
            }
        }
    }
}
