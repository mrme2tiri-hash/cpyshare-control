package local.tablet.companion;

import android.content.Context;
import com.tananaev.adblib.AdbConnection;
import com.tananaev.adblib.AdbStream;
import java.io.*;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Local ARM64 trial. SDP travels only inside wireless debugging. */
final class RtcVideo extends TcpVideo {
    private volatile Process viewer;
    private AdbStream source;

    private static byte[] line(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        while (bytes.size() < 32768) {
            int b = in.read();
            if (b < 0) break;
            bytes.write(b);
            if (b == 10) return bytes.toByteArray();
        }
        throw new IOException("Invalid relay response");
    }

    // Both helpers are outside the app process. Never log SDP, addresses,
    // shell output or arbitrary strings from the remote peer.
    static String diagnostic(String value) {
        if (value.matches("RTC_ERROR (address|bind|peer|signal|parse|remote|description|local|candidate|channel) "
                + "(permission|address-unavailable|unsupported|eof|failed)|RTC_EXIT [0-9]{1,3}")) return value;
        if (value.contains("CANNOT LINK EXECUTABLE")) return "linker failure";
        if (value.contains("Permission denied") || value.contains("permission denied")) return "permission denied";
        if (value.contains("fatal error:") || value.contains("panic:")) return "runtime failure";
        return "unexpected output";
    }

    private byte[] description(Context app, String side, InputStream in) throws IOException {
        byte[] response = line(in);
        if (response[0] != '{') {
            AppLog.event(app, "WebRTC · " + side + " · "
                    + diagnostic(new String(response, StandardCharsets.US_ASCII).trim()));
            throw new IOException("Missing WebRTC description");
        }
        return response;
    }

    private void monitor(Context app, Process process) {
        new Thread(() -> {
            try (BufferedReader errors = new BufferedReader(new InputStreamReader(process.getErrorStream()))) {
                boolean reported = false;
                String message;
                while ((message = errors.readLine()) != null) {
                    if (!reported) AppLog.event(app, "WebRTC · viewer · " + diagnostic(message));
                    reported = true;
                }
            } catch (IOException ignored) {}
            try {
                int status = process.waitFor();
                if (status != 0 && !cancelled) AppLog.event(app, "WebRTC · viewer exit=" + status);
            } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        }, "rtc-viewer-status").start();
    }

    private volatile boolean cancelled;

    private boolean cached(AdbConnection adb, String path, String hash) throws Exception {
        try (AdbStream check = adb.open("exec:sha256sum " + path + " 2>/dev/null || echo missing")) {
            return new String(line(LocalAdb.reader(check, null)), "US-ASCII").startsWith(hash + " ");
        }
    }

    @Override DataInputStream open(Context app, AdbConnection adb, Socket control, String id) throws Exception {
        File exe = new File(app.getApplicationInfo().nativeLibraryDir, "libvideo.so");
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(exe)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) sha.update(buf, 0, n);
        }
        String hash = AudioServer.hex(sha.digest());
        String path = "/data/local/tmp/cpyshare-rtc-" + hash;
        if (!cached(adb, path, hash)) {
            AppLog.event(app, "WebRTC · installing source helper");
            LocalAdb.upload(app, adb, path, "libvideo.so");
            if (!cached(adb, path, hash)) throw new IOException("Invalid helper");
        }
        AppLog.event(app, "WebRTC · source helper verified");
        String host = control.getInetAddress().getHostAddress();
        if (!host.matches("[0-9.]+")) throw new IOException("IPv4 required");
        source = adb.open("exec:chmod 500 " + path + " && " + path + " " + host + " " + id
                + " 2>/dev/null; echo RTC_EXIT $?");
        AppLog.event(app, "WebRTC · source process requested");
        viewer = new ProcessBuilder(exe.getPath(), control.getLocalAddress().getHostAddress()).start();
        monitor(app, viewer);
        AppLog.event(app, "WebRTC · viewer started");
        DataInputStream data = new DataInputStream(new BufferedInputStream(viewer.getInputStream(), 1024 * 1024));
        source.write(description(app, "viewer", data));
        AppLog.event(app, "WebRTC · offer sent");
        OutputStream signaling = viewer.getOutputStream();
        signaling.write(description(app, "source", LocalAdb.reader(source,null)));
        signaling.flush();
        AppLog.event(app, "WebRTC · answer received");
        int ready = data.read();
        if (ready != 1) {
            if (ready == 'R') AppLog.event(app, "WebRTC · viewer · "
                    + diagnostic("R" + new String(line(data), StandardCharsets.US_ASCII).trim()));
            throw new IOException("WebRTC unavailable");
        }
        return data;
    }

    @Override void ready() {}
    @Override void cancel() {
        Process p = viewer;
        if (p != null && p.isAlive()) {
            cancelled = true;
            p.destroy();
        }
    }
    @Override public void close() {
        cancel();
        if (source != null) try { source.close(); } catch (IOException ignored) {}
    }
}
