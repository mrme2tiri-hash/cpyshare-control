package local.tablet.companion;

import android.content.Context;
import android.util.Base64;
import com.tananaev.adblib.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** An explicit, authorized legacy ADB connection to one private TV. Audio only. */
final class LocalAdb {
    static InetAddress address(String host) throws IOException {
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw new IOException("Enter the TV IPv4 address");
        String[] parts = host.split("[.]");
        byte[] raw = new byte[4];
        for (int i = 0; i < 4; i++) raw[i] = (byte)Integer.parseInt(parts[i]);
        InetAddress ip = InetAddress.getByAddress(raw);
        if (!ip.isSiteLocalAddress() || !host.equals(ip.getHostAddress()))
            throw new IOException("Use a private TV address");
        return ip;
    }

    private static synchronized AdbCrypto identity(Context c) throws Exception {
        File priv = new File(c.getNoBackupFilesDir(), "tv-adb.key");
        File pub = new File(c.getNoBackupFilesDir(), "tv-adb.pub");
        AdbBase64 encoder = bytes -> Base64.encodeToString(bytes, Base64.NO_WRAP);
        if (priv.exists() && pub.exists()) return AdbCrypto.loadAdbKeyPair(encoder, priv, pub);
        AdbCrypto key = AdbCrypto.generateAdbKeyPair(encoder);
        key.saveAdbKeyPair(priv, pub);
        return key;
    }

    static byte[] header(String tag, int value) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .put(tag.getBytes(StandardCharsets.US_ASCII)).putInt(value).array();
    }

    private static void upload(Context c, AdbConnection adb, String path) throws Exception {
        try (AdbStream sync = adb.open("sync:");
             InputStream jar = c.getAssets().open("scrcpy-server.jar")) {
            byte[] name = (path + ",33152").getBytes(StandardCharsets.US_ASCII);
            sync.write(header("SEND", name.length));
            sync.write(name);
            byte[] data = new byte[4088];
            int count;
            while ((count = jar.read(data)) > 0) {
                sync.write(ByteBuffer.allocate(count + 8).put(header("DATA", count)).put(data, 0, count).array());
            }
            sync.write(header("DONE", (int)(System.currentTimeMillis() / 1000)));
            byte[] response = new byte[4];
            new DataInputStream(reader(sync)).readFully(response);
            if (!"OKAY".equals(new String(response, StandardCharsets.US_ASCII))) throw new IOException("Upload failed");
            sync.write(header("QUIT", 0));
        }
    }

    private static InputStream reader(AdbStream stream) {
        return new InputStream() {
            byte[] packet = new byte[0];
            int offset;
            public int read(byte[] out, int start, int count) throws IOException {
                if (count == 0) return 0;
                while (offset == packet.length) {
                    try { packet = stream.read(); offset = 0; }
                    catch (InterruptedException stopped) { throw new InterruptedIOException(); }
                }
                int len = Math.min(count, packet.length - offset);
                System.arraycopy(packet, offset, out, start, len);
                offset += len;
                return len;
            }
            public int read() throws IOException {
                byte[] b = new byte[1];
                read(b, 0, 1);
                return b[0] & 255;
            }
        };
    }

    static void media(AdbConnection adb, boolean play) throws Exception {
        try (AdbStream key = adb.open("shell:input keyevent " + (play ? 126 : 127))) {
            try { key.read(); } catch (IOException closed) { }
        }
    }

    static boolean available() {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", 5555), 1200);
            return true;
        } catch (IOException unavailable) { return false; }
    }

    // Only an already reachable, explicitly authorized local daemon can change mode.
    static void configure(Context c, int port, boolean enable) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", port), 3000);
            socket.setSoTimeout(55000);
            try (AdbConnection adb = AdbConnection.create(socket, identity(c))) {
                if (!adb.connect(50, TimeUnit.SECONDS, false)) throw new IOException("Authorization needed");
                socket.setSoTimeout(5000);
                try (AdbStream request = adb.open(enable ? "tcpip:5555" : "usb:")) {
                    request.read();
                }
            }
        }
    }

    static final class UnsupportedSpeakers extends IOException {
        UnsupportedSpeakers() {
            super("Keeping TV speakers on over ADB requires Android 13+ on the TV. Try Share → Android capture on the TV.");
        }
    }

    static String audioOptions(boolean duplicate) {
        return duplicate ? "audio_source=playback audio_dup=true" : "audio_source=output";
    }

    interface Player { void play(DataInputStream audio, AdbConnection adb) throws Exception; }

    static void listen(Context c, String host, Socket socket, boolean duplicate, Player player) throws Exception {
        socket.connect(new InetSocketAddress(host == null ? InetAddress.getByName("127.0.0.1") : address(host), 5555), 5000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(60000);
        try (AdbConnection adb = AdbConnection.create(socket, identity(c))) {
            if (!adb.connect(55, TimeUnit.SECONDS, false)) throw new IOException("Authorize this phone");
            socket.setSoTimeout(12000);
            if (duplicate) {
                try (AdbStream sdk = adb.open("shell:getprop ro.build.version.sdk")) {
                    String version = new String(sdk.read(), StandardCharsets.US_ASCII).trim();
                    if (!version.matches("[0-9]{2,3}") || Integer.parseInt(version) < 33)
                        throw new UnsupportedSpeakers();
                }
            }
            String id = String.format(Locale.ROOT, "%08x", new java.security.SecureRandom().nextInt(Integer.MAX_VALUE));
            String path = "/data/local/tmp/cpyshare-" + id + ".jar";
            upload(c, adb, path);
            // Bind cleanup to this one child, including when ADB hangs up while
            // the TV is silent. Never stop other scrcpy sessions on the TV.
            String command = "shell:trap 'if [ -n \"$child\" ]; then kill \"$child\" 2>/dev/null; fi; rm -f "
                    + path + "' EXIT; trap 'exit 1' HUP TERM INT; CLASSPATH=" + path
                    + " app_process / com.genymobile.scrcpy.Server 5.0.1 scid=" + id
                    + " tunnel_forward=true video=false control=false " + audioOptions(duplicate) + " audio_codec=raw"
                    + " raw_stream=true cleanup=false power_on=false & child=$!; wait \"$child\"; child=";
            try (AdbStream shell = adb.open(command)) {
                for (int attempt = 0; attempt < 60 && !shell.isClosed(); attempt++) {
                    Thread.sleep(100);
                    AdbStream audio;
                    try { audio = adb.open("localabstract:scrcpy_" + id); }
                    catch (ConnectException waiting) { continue; }
                    try (AdbStream active = audio) {
                        DataInputStream input = new DataInputStream(reader(active));
                        player.play(input, adb);
                    }
                    return;
                }
                throw new IOException("TV audio unavailable");
            }
        }
    }
}
