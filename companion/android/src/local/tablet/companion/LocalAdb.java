package local.tablet.companion;

import android.content.Context;
import android.util.Base64;
import com.tananaev.adblib.*;
import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;

/** An explicit ADB connection to a single sharing device. */
final class LocalAdb {
    static InetAddress address(String host) throws IOException {
        if (!host.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) throw new IOException("Enter the sharing device’s IPv4 address");
        String[] parts = host.split("[.]");
        byte[] raw = new byte[4];
        for (int i = 0; i < 4; i++) raw[i] = (byte)Integer.parseInt(parts[i]);
        InetAddress ip = InetAddress.getByAddress(raw);
        if (!AudioInvite.allowed(ip) || !host.equals(ip.getHostAddress()))
            throw new IOException("Use a private IPv4 address");
        return ip;
    }

    private static boolean reportedIdentity;

    static synchronized AdbCrypto identity(Context c) throws Exception {
        File priv = new File(c.getNoBackupFilesDir(), "tv-adb.key");
        File pub = new File(c.getNoBackupFilesDir(), "tv-adb.pub");
        AdbBase64 encoder = bytes -> Base64.encodeToString(bytes, Base64.NO_WRAP);
        if (priv.exists() && pub.exists()) {
            AdbCrypto saved = AdbCrypto.loadAdbKeyPair(encoder, priv, pub);
            if (!reportedIdentity) AppLog.event(c, "ADB client identity loaded from storage");
            reportedIdentity = true;
            return saved;
        }
        AdbCrypto key = AdbCrypto.generateAdbKeyPair(encoder);
        key.saveAdbKeyPair(priv, pub);
        AppLog.event(c, "ADB client identity generated");
        reportedIdentity = true;
        return key;
    }

    static byte[] header(String tag, int value) {
        return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
                .put(tag.getBytes(StandardCharsets.US_ASCII)).putInt(value).array();
    }

    interface SyncWriter { void write(byte[] packet) throws Exception; }

    // ADB acknowledges each WRTE. Pack several sync records per WRTE while
    // respecting both the peer's negotiated limit and sync's 64 KiB DATA cap.
    static int sendFile(InputStream jar, String path, int maxData, int modified, SyncWriter out) throws Exception {
        byte[] name = (path + ",33152").getBytes(StandardCharsets.US_ASCII);
        if (maxData < name.length + 8) throw new IOException("Invalid ADB packet limit");
        ByteBuffer packet = ByteBuffer.allocate(Math.min(maxData, 256 * 1024));
        packet.put(header("SEND", name.length)).put(name);
        int writes = 0;
        while (true) {
            if (packet.remaining() <= 8) {
                out.write(Arrays.copyOf(packet.array(), packet.position()));
                writes++;
                packet.clear();
            }
            int start = packet.position();
            int capacity = Math.min(65536, packet.remaining() - 8);
            int length = 0;
            while (length < capacity) {
                int n = jar.read(packet.array(), start + 8 + length, capacity - length);
                if (n < 0) break;
                if (n == 0) throw new IOException("Empty asset read");
                length += n;
            }
            if (length == 0) break;
            packet.put(header("DATA", length));
            packet.position(start + 8 + length);
        }
        packet.put(header("DONE", modified));
        out.write(Arrays.copyOf(packet.array(), packet.position()));
        return writes + 1;
    }

    static void upload(Context c, AdbConnection adb, String path, String asset) throws Exception {
        long start = android.os.SystemClock.elapsedRealtime();
        try (AdbStream sync = adb.open("sync:");
             InputStream jar = asset.equals("libvideo.so") ? new java.io.FileInputStream(new java.io.File(c.getApplicationInfo().nativeLibraryDir, asset)) : c.getAssets().open(asset)) {
            int writes = sendFile(jar, path, adb.getMaxData(), (int)(System.currentTimeMillis() / 1000), sync::write);
            byte[] response = new byte[4];
            new DataInputStream(reader(sync, null)).readFully(response);
            if (!"OKAY".equals(new String(response, StandardCharsets.US_ASCII))) throw new IOException("Upload failed");
            sync.write(header("QUIT", 0));
            AppLog.event(c, "ADB upload " + asset + " · writes=" + writes + " · "
                    + (android.os.SystemClock.elapsedRealtime() - start) + " ms");
        }
    }

    // Counts ADB packets or TLS reads consumed before audio decoding.
    static final class Traffic {
        private long bytes, packets;
        private int largest;
        volatile long lastPacket;
        volatile boolean tcp;
        volatile String fallback = "";

        synchronized void record(int size) {
            if (size > 0) lastPacket = android.os.SystemClock.elapsedRealtime();
            bytes += size;
            packets++;
            largest = Math.max(largest, size);
        }

        synchronized String sample(long elapsedMs) {
            String label = tcp ? "Direct TCP · TLS" : fallback.isEmpty() ? "Via ADB" : "Via ADB · Fallback (" + fallback + ")";
            String result = label + " · " + bytes * 1000 / elapsedMs + " B/s · "
                    + packets + (tcp ? " reads" : packets == 1 ? " packet" : " packets") + " · Max " + largest + " B";
            reset();
            return result;
        }

        synchronized void reset() {
            bytes = packets = largest = 0;
        }
    }

    static InputStream reader(AdbStream stream, Traffic traffic) {
        return new InputStream() {
            byte[] packet = new byte[0];
            int offset;
            public int read(byte[] out, int start, int count) throws IOException {
                if (count == 0) return 0;
                while (offset == packet.length) {
                    try {
                        packet = stream.read();
                        if (traffic != null) traffic.record(packet.length);
                        offset = 0;
                    }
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

    static void media(AdbConnection adb, int command) throws Exception {
        int code = command == 'G' ? 126 : command == 'S' || command == 'P' ? 127 : AudioControl.mediaKey(command);
        if (code == 0) return;
        try (AdbStream key = adb.open("shell:input keyevent " + code)) {
            try { key.read(); } catch (IOException closed) { }
        }
    }

    static InetAddress target(String host) throws IOException {
        return host == null ? InetAddress.getByName("127.0.0.1") : address(host);
    }

    static boolean available(Context context, String host) {
        try (Socket socket = new Socket()) {
            ShareNetwork.connect(context, socket, target(host), 5555, 1200);
            return true;
        } catch (IOException unavailable) { return false; }
    }

    static AdbConnection connect(Context c, String host, Socket socket, int port, boolean wireless)
            throws Exception {
        if (port < 1024 || port > 65535) throw new IOException("Invalid ADB port");
        AppLog.event(c, "ADB " + (wireless ? "wireless" : "legacy") + " port=" + port);
        ShareNetwork.connect(c, socket, target(host), port, 5000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(60000);
        AdbCrypto key = identity(c);
        Socket transport;
        try {
            transport = wireless ? WirelessAdb.upgrade(c, socket) : new Transport(socket, null);
        } catch (Exception failure) {
            AppLog.event(c, "ADB negotiation · " + ShareNetwork.reason(failure));
            throw failure;
        }
        AdbConnection adb = AdbConnection.create(transport, key);
        try {
            if (!adb.connect(55, TimeUnit.SECONDS, false)) throw new IOException("Authorization needed");
            AppLog.event(c, "ADB authorized");
            transport.setSoTimeout(12000);
            return adb;
        } catch (Exception failure) {
            AppLog.event(c, "ADB authorization · " + ShareNetwork.reason(failure));
            adb.close();
            throw failure;
        }
    }

    // Only the two confirmed daemon mode requests are exposed. A change can
    // restart adbd before the reply arrives. Check the port independently.
    static void configure(Context c, String host, int port, boolean wireless, boolean enable) throws Exception {
        try (Socket socket = new Socket();
             AdbConnection adb = connect(c, host, socket, port, wireless)) {
            AdbStream request = adb.open(enable ? "tcpip:5555" : "usb:");
            try { request.read(); }
            finally {
                // A restart may close the transport before the final CLSE.
                try { request.close(); } catch (IOException disconnected) { }
            }
        }
    }

    static final class UnsupportedSpeakers extends IOException {
        UnsupportedSpeakers() {
            super("Keeping speakers on over ADB requires Android 13+ on the sharing device. Try Share → Android capture.");
        }
    }

    static String audioOptions(boolean duplicate) {
        return duplicate ? "audio_source=playback audio_dup=true" : "audio_source=output";
    }

    interface Player { void play(DataInputStream audio, AdbConnection adb) throws Exception; }

    static int opusBitrate(boolean dual) { return dual ? 128000 : 192000; }

    static void listen(Context c, String host, Socket socket, int port, boolean wireless,
                       boolean duplicate, boolean opus, int opusBitrate, Traffic traffic, TcpAudio relay, Player player) throws Exception {
        if (wireless) port = SharingDevices.refresh(c, host, port);
        try (AdbConnection adb = connect(c, host, socket, port, wireless)) {
            if (wireless && host != null) c.getSharedPreferences("direct", Context.MODE_PRIVATE)
                    .edit().putInt(SharingDevices.key(host) + "TlsPort", port).apply();
            if (duplicate) {
                try (AdbStream sdk = adb.open("shell:getprop ro.build.version.sdk")) {
                    String version = new String(sdk.read(), StandardCharsets.US_ASCII).trim();
                    if (!version.matches("[0-9]{2,3}") || Integer.parseInt(version) < 33)
                        throw new UnsupportedSpeakers();
                }
            }
            String id = String.format(Locale.ROOT, "%08x", new java.security.SecureRandom().nextInt(Integer.MAX_VALUE));
            String path = "/data/local/tmp/cpyshare-" + id + ".jar";
            upload(c, adb, path, "scrcpy-server.jar");
            // Bind cleanup to this one child, including when ADB hangs up while
            // the sharing device is silent. Never stop other scrcpy sessions.
            String command = "shell:trap 'if [ -n \"$child\" ]; then kill \"$child\" 2>/dev/null; fi; rm -f "
                    + path + "' EXIT; trap 'exit 1' HUP TERM INT; CLASSPATH=" + path
                    + " app_process / com.genymobile.scrcpy.Server 5.0.1 scid=" + id
                    + " tunnel_forward=true video=false control=false " + audioOptions(duplicate)
                    + (opus ? " audio_codec=opus audio_bit_rate=" + opusBitrate + " send_device_meta=false send_stream_meta=false send_dummy_byte=false send_frame_meta=true"
                            : " audio_codec=raw raw_stream=true")
                    + " cleanup=false power_on=false & child=$!; wait \"$child\"; child=";
            boolean direct = false;
            if (relay != null) {
                try {
                    relay.connect(c, adb, socket, id);
                    direct = true;
                } catch (Exception failed) {
                    AppLog.event(c, "Audio TCP relay · " + ShareNetwork.reason(failed));
                    relay.close();
                    if (socket.isClosed() || failed instanceof InterruptedException) throw failed;
                    if (!TcpAudio.allowFallback(c)) throw new TcpAudio.Unavailable(failed);
                    traffic.fallback = failed instanceof SocketTimeoutException
                            ? "source could not reach listener" : failed.getClass().getSimpleName();
                }
            }
            try (AdbStream shell = adb.open(command)) {
                if (direct) {
                    player.play(relay.start(traffic), adb);
                    return;
                }
                for (int attempt = 0; attempt < 60 && !shell.isClosed(); attempt++) {
                    Thread.sleep(100);
                    AdbStream audio;
                    try { audio = adb.open("localabstract:scrcpy_" + id); }
                    catch (ConnectException waiting) { continue; }
                    try (AdbStream active = audio) {
                        DataInputStream input = new DataInputStream(reader(active, traffic));
                        player.play(input, adb);
                    }
                    return;
                }
                throw new IOException("Sharing device audio unavailable");
            }
        }
    }

    // The advertised receive limit is per ADB message. Keep adblib's
    // checksum protocol and let the remote daemon choose smaller writes.
    static byte[] hello() {
        return AdbProtocol.generateMessage(AdbProtocol.CMD_CNXN, AdbProtocol.CONNECT_VERSION,
                1 << 20, AdbProtocol.CONNECT_PAYLOAD);
    }

    // Wireless has already exchanged CNXN before TLS. Replay its response
    // prefix and consume adblib's first write. Legacy sends our CNXN here.
    static final class Transport extends Socket {
        private final Socket socket;
        private final boolean negotiated;
        private final InputStream input;
        Transport(Socket socket, byte[] prefix) throws IOException {
            this.socket = socket;
            negotiated = prefix != null;
            input = !negotiated ? socket.getInputStream() : new SequenceInputStream(new ByteArrayInputStream(prefix), socket.getInputStream());
        }
        @Override public InputStream getInputStream() { return input; }
        @Override public OutputStream getOutputStream() throws IOException {
            return new FilterOutputStream(socket.getOutputStream()) {
                boolean first = true;
                @Override public void write(byte[] b, int off, int len) throws IOException {
                    if (!first) { out.write(b, off, len); return; }
                    if (!Arrays.equals(Arrays.copyOfRange(b, off, off + len), AdbProtocol.generateConnect()))
                        throw new IOException("Unexpected initial ADB command");
                    first = false;
                    if (!negotiated) out.write(hello());
                }
            };
        }
        @Override public void setTcpNoDelay(boolean enabled) throws SocketException { socket.setTcpNoDelay(enabled); }
        @Override public void setSoTimeout(int ms) throws SocketException { socket.setSoTimeout(ms); }
        @Override public void close() throws IOException { socket.close(); }
    }
}
