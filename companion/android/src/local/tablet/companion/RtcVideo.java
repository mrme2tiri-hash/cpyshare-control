package local.tablet.companion;

import android.content.Context;
import com.tananaev.adblib.AdbConnection;
import com.tananaev.adblib.AdbStream;
import java.io.*;
import java.net.Socket;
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
        source = adb.open("exec:chmod 500 " + path + " && exec " + path + " " + host + " " + id + " 2>/dev/null");
        AppLog.event(app, "WebRTC · source process requested");
        viewer = new ProcessBuilder(exe.getPath(), control.getLocalAddress().getHostAddress()).start();
        AppLog.event(app, "WebRTC · viewer started");
        DataInputStream data = new DataInputStream(new BufferedInputStream(viewer.getInputStream(),65536));
        source.write(line(data));
        AppLog.event(app, "WebRTC · offer sent");
        OutputStream signaling = viewer.getOutputStream();
        signaling.write(line(LocalAdb.reader(source,null)));
        signaling.flush();
        AppLog.event(app, "WebRTC · answer received");
        if (data.read() != 1) throw new IOException("WebRTC unavailable");
        return data;
    }

    @Override void ready() {}
    @Override void cancel() {
        Process p = viewer;
        if (p != null) p.destroy();
    }
    @Override public void close() {
        cancel();
        if (source != null) try { source.close(); } catch (IOException ignored) {}
    }
}
