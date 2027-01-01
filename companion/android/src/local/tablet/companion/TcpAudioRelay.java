package local.tablet.companion;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.io.*;
import java.net.InetSocketAddress;
import javax.net.ssl.SSLSocket;

/** Short-lived app_process entry point on the authorized source. It forwards
 * the existing scrcpy byte stream without decoding or modifying it. */
public final class TcpAudioRelay {
    static final int SOCKET_BYTES = 256 * 1024;

    static void tune(java.net.Socket socket) {
        try {
            if (socket.getSendBufferSize() < SOCKET_BYTES) socket.setSendBufferSize(SOCKET_BYTES);
            if (socket.getReceiveBufferSize() < SOCKET_BYTES) socket.setReceiveBufferSize(SOCKET_BYTES);
        } catch (java.net.SocketException ignored) { /* Leave system defaults in place. */ }
    }

    static String readInvite(InputStream input) throws IOException {
        StringBuilder text = new StringBuilder();
        while (text.length() <= 150) {
            int value = input.read();
            if (value == '\n') return text.toString();
            if (value < 32 || value > 126) break;
            text.append((char)value);
        }
        throw new IOException("Incomplete TCP audio invitation");
    }

    static LocalSocket capture(String id) throws Exception {
        LocalSocketAddress endpoint = new LocalSocketAddress("scrcpy_" + id,
                LocalSocketAddress.Namespace.ABSTRACT);
        for (int attempt = 0; attempt < 60; attempt++) {
            LocalSocket socket = new LocalSocket();
            try {
                socket.connect(endpoint);
                return socket;
            } catch (IOException waiting) {
                socket.close();
                Thread.sleep(100);
            }
        }
        throw new IOException("No capture socket");
    }

    static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[65536];
        int n;
        while ((n = input.read(buffer)) != -1) output.write(buffer, 0, n);
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !args[0].matches("[0-9a-f]{8}")) return;
        String code = readInvite(new FileInputStream(FileDescriptor.in));
        if (!code.startsWith("cpy1/")) return;
        AudioInvite invite = new AudioInvite(code);
        try (SSLSocket tls = (SSLSocket)Link.socket(invite.pin)) {
            tune(tls);
            tls.connect(new InetSocketAddress(invite.address, invite.port), 3000);
            tls.setSoTimeout(5000);
            tls.setTcpNoDelay(true);
            tls.startHandshake();
            OutputStream out = tls.getOutputStream();
            out.write(invite.request());
            if (tls.getInputStream().read() != 1) return;
            try (LocalSocket audio = capture(args[0])) {
                copy(audio.getInputStream(), out);
            }
        }
    }
}
