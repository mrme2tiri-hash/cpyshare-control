package local.tablet.companion;

import android.content.Context;
import com.tananaev.adblib.AdbConnection;
import com.tananaev.adblib.AdbStream;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Owned by one receiving peer. The ADB socket stays open for control,
 * metadata and capture lifetime. Only the audio payload takes this path. */
final class TcpAudio implements Closeable {
    private final int slot;
    private volatile AudioServer endpoint;
    private volatile boolean closed;
    private AdbStream process;
    private Socket tls;

    static boolean allowFallback(Context context) {
        return context.getSharedPreferences("direct", Context.MODE_PRIVATE).getBoolean("adbFallback", false);
    }

    static final class Unavailable extends IOException {
        Unavailable(Exception cause) {
            super("Direct TCP audio could not connect. Retry or choose Via ADB in Extra → Audio transport.", cause);
        }
    }

    TcpAudio(int slot) { this.slot = slot; }

    void connect(Context context, AdbConnection adb, Socket control, String id) throws Exception {
        if (closed || !AudioInvite.allowed(control.getLocalAddress()))
            throw new IOException("No private interface");
        String path = "/data/local/tmp/cpyshare-tcp-" + UUID.randomUUID() + ".jar";
        LocalAdb.upload(context, adb, path, "media.jar");
        // The one-use ticket travels through the authorized stream, never in argv.
        // Save stdin explicitly for the child. Stop just this helper if the
        // ADB session goes away while the source is silent.
        process = adb.open("shell:trap 'if [ -n \"$child\" ]; then kill \"$child\" 2>/dev/null; fi; rm -f "
                + path + "' EXIT; trap 'exit 1' HUP TERM INT; chmod 400 " + path
                + " || exit 1; exec 3<&0; CLASSPATH=" + path
                + " app_process / local.tablet.companion.TcpAudioRelay " + id
                + " <&3 3<&- 2>/dev/null & child=$!; exec 3<&-; wait \"$child\"; child=");
        endpoint = AudioServer.relay(control.getLocalAddress(), slot);
        if (closed) throw new IOException("Stopped");
        process.write((endpoint.invite + "\n").getBytes(StandardCharsets.US_ASCII));
        AppLog.event(context, "Audio TCP · waiting for source callback · slot=" + slot);
        try {
            tls = endpoint.acceptRelay(control.getInetAddress());
        } catch (IOException failure) {
            AppLog.event(context, "Audio TCP · " + endpoint.relayStage + " failed · slot=" + slot);
            throw failure;
        }
        AppLog.event(context, "Audio TCP · return connection authenticated · slot=" + slot + " · receiveBufferBytes=" + tls.getReceiveBufferSize());
        tls.setTcpNoDelay(true);
        tls.setSoTimeout(0);
    }

    DataInputStream start(LocalAdb.Traffic traffic) throws IOException {
        traffic.tcp = true;
        tls.getOutputStream().write(1);
        return new DataInputStream(meter(tls.getInputStream(), traffic));
    }

    static InputStream meter(InputStream source, LocalAdb.Traffic traffic) {
        return new BufferedInputStream(new FilterInputStream(source) {
            @Override public int read(byte[] b, int off, int len) throws IOException {
                int n = super.read(b, off, len);
                if (n > 0) traffic.record(n);
                return n;
            }
        }, 65536);
    }

    // Can run on the peer shutdown worker while the connection is opening.
    void cancel() {
        closed = true;
        AudioServer server = endpoint;
        if (server != null) server.close();
    }

    @Override public void close() {
        cancel();
        if (process != null) try { process.close(); } catch (IOException ignored) {}
    }
}
