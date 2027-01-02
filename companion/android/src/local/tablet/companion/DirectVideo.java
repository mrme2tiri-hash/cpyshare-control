package local.tablet.companion;

import android.content.Context;
import android.content.Intent;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;
import com.tananaev.adblib.AdbConnection;
import com.tananaev.adblib.AdbStream;
import java.io.*;
import java.net.ConnectException;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;

/** One fullscreen scrcpy 5 video session. Nothing here owns an audio service or its ADB socket. */
final class DirectVideo {
    private final Context app;
    private final Intent target;
    private volatile VideoMode mode;
    private volatile int requested;
    private VideoMode.Rate adaptive = new VideoMode.Rate();
    private volatile String transport = "";
    private volatile String dimensions = "";
    private long started, receivedBytes, frames;

    VideoMode mode() { return mode; }

    private int initialRate(VideoMode selection) {
        return viewOnly() || selection == VideoMode.QUALITY ? selection.mbps
                : selection == VideoMode.LATENCY ? 1 : 2;
    }

    synchronized void select(VideoMode choice) {
        if (choice == mode) return;
        requested = initialRate(choice);
        adaptive = new VideoMode.Rate(requested);
        mode = choice;
        String prefix = SharingDevices.key(target.getStringExtra("tvAddress"));
        app.getSharedPreferences("direct", Context.MODE_PRIVATE).edit()
                .putString(prefix + "VideoMode", choice.name()).apply();
        AppLog.event(app, "Direct video · " + choice.label);
    }

    private static final class QueuedVideo extends IOException {}
    private String health = "Measuring…";
    private final VideoMode.Backlog backlog = new VideoMode.Backlog();
    private volatile boolean resetEncoder;
    private long qualityStep;

    private long videoWindow, previousPacket, minOffset = Long.MAX_VALUE, maxLag, maxGap, windowBytes;
    private synchronized boolean received(int size, long pts, boolean keyframe) throws QueuedVideo {
        long now = android.os.SystemClock.elapsedRealtime();
        if (mode == VideoMode.ADAPTIVE) requested = adaptive.sample(now, pts / 1000, directTcp);
        receivedBytes += size;
        long offset = now - pts / 1000;
        if (previousPacket == 0 || offset < minOffset - 1000) {
            minOffset = offset;
            videoWindow = now;
            previousPacket = now;
        }
        minOffset = Math.min(minOffset, offset);
        long lag = offset - minOffset;
        maxLag = Math.max(maxLag, lag);
        maxGap = Math.max(maxGap, now - previousPacket);
        previousPacket = now;
        windowBytes += size;
        if (now - videoWindow >= 3000) {
            health = "Video · " + (maxLag >= 150 ? "Delayed" : "Steady") + " · Peak backlog " + maxLag + " ms";
            AppLog.event(app, "Video · targetMbps=" + requested + " · receivedKbps="
                    + windowBytes * 8 / (now - videoWindow) + " · peakRelativeDelayMs=" + maxLag
                    + " · maxFrameGapMs=" + maxGap + " · " + ConnectionHealth.snapshot(app));
            videoWindow = now;
            windowBytes = maxLag = maxGap = 0;
        }
        if (viewOnly()) return true;
        VideoMode.Backlog.Action action = backlog.sample(now, lag, keyframe);
        if (action == VideoMode.Backlog.Action.RESET || action == VideoMode.Backlog.Action.RECONNECT) {
            requested = 1;
            adaptive = new VideoMode.Rate(1);
            qualityStep = now + 6000;
            AppLog.event(app, "Direct video · backlog=" + lag + " ms · " + action);
            if (action == VideoMode.Backlog.Action.RECONNECT) throw new QueuedVideo();
            resetEncoder = true;
        }
        int ceiling = directTcp ? VideoMode.TCP_MAX_MBPS : mode.mbps;
        if (mode == VideoMode.QUALITY && requested < ceiling) {
            if (lag > 150) qualityStep = now + 6000;
            if (now >= qualityStep) {
                requested = Math.min(requested * 2, ceiling);
                qualityStep = now + 6000;
            }
        }
        return action == VideoMode.Backlog.Action.PLAY;
    }

    synchronized String statistics() {
        if (dimensions.isEmpty()) return "Waiting for video…";
        long now = android.os.SystemClock.elapsedRealtime();
        long elapsed = now - started;
        if (elapsed < 500) return dimensions + "\n" + transport;
        String result = String.format(Locale.ROOT, "%s · %.0f FPS · %.1f Mbps",
                dimensions, frames * 1000.0 / elapsed, receivedBytes * .008 / elapsed);
        started = now;
        receivedBytes = frames = 0;
        return result + "\n" + transport + "\n" + health + "\n" + ConnectionHealth.snapshot(app);
    }

    private volatile Socket socket = new Socket();
    private volatile boolean closed;
    private Thread worker;
    volatile AdbConnection mixerConnection;
    volatile RemoteRotation rotation;
    java.util.function.Consumer<DirectKeys> lockChanged;
    boolean viewOnly() { return target.hasExtra("screenInvite"); }
    boolean encrypted() { return target.getBooleanExtra("adbWireless", true); }

    private void watchLock(AdbConnection adb, String id, Socket session) {
        String path = "/data/local/tmp/cpyshare-keys-" + id + ".jar";
        try {
            LocalAdb.upload(app, adb, path, "keys.jar");
            try (AdbStream stream = adb.open("exec:trap 'rm -f " + path + "' EXIT; chmod 444 " + path
                    + " && CLASSPATH=" + path + " app_process / local.tablet.keypad.KeySink direct 2>/dev/null")) {
                DirectKeys keys = new DirectKeys(stream);
                boolean locked = false;
                while (!closed && socket == session) {
                    boolean next = keys.request(127).equals("locked");
                    if (session != socket) return;
                    if (next != locked) lockChanged.accept(next ? keys : null);
                    locked = next;
                    Thread.sleep(1200);
                }
            }
        } catch (Exception unavailable) {
            if (!closed && !(unavailable instanceof InterruptedException)) AppLog.event(app, "Lock status unavailable");
        } finally { if (session == socket) lockChanged.accept(null); }
    }

    DirectVideo(Context app, Intent target) {
        this.app = app;
        this.target = target;
        mode = VideoMode.saved(app.getSharedPreferences("direct", Context.MODE_PRIVATE),
                SharingDevices.key(target.getStringExtra("tvAddress")));
        requested = initialRate(mode);
    }

    void start(Surface surface, BlockingQueue<String> events, MirrorPreview.Listener listener) {
        if (closed || worker != null) { surface.release(); return; }
        worker = new Thread(() -> {
            String reason = "Video disconnected.";
            AppLog.event(app, "Direct video requested · " + mode.label);
            try {
                for (int attempt = 0; !closed; attempt++) {
                    if (attempt > 0) {
                        listener.reconnecting();
                        lockChanged.accept(null);
                        AppLog.event(app, "Direct video · network recovery attempt=" + attempt);
                        Thread.sleep(1000L * attempt);
                        if (closed) break;
                        events.clear();
                        socket = new Socket();
                    }
                    long started = android.os.SystemClock.elapsedRealtime();
                    try {
                        if (viewOnly()) {
                            stage = "screen sharing";
                            receiveScreen(surface, listener);
                            reason = "Screen sharing ended.";
                        } else reason = stream(surface, events, listener);
                        break;
                    } catch (Exception error) {
                        if (closed) break;
                        AppLog.event(app, "Direct video " + stage + " · " + ShareNetwork.reason(error));
                        if (viewOnly()) {
                            reason = stage.equals("viewing") ? "Screen sharing ended." : "Check the network and scan a fresh screen invite.";
                            break;
                        }
                        reason = stage.equals("connection") ? AdbSetup.failureMessage(error, encrypted())
                                : "Direct video " + stage + " ended. Check the device connection.";
                        // Allow the default-network callback to catch up with a broken socket.
                        if (error instanceof IOException && attempt == 0) Thread.sleep(350);
                        if (!retry(error, attempt, ShareNetwork.lastChange >= started)) break;
                    } finally { disconnect(); }
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } finally {
                surface.release();
                if (!closed) listener.ended(reason);
                AppLog.event(app, "Direct video closed");
            }
        }, "direct-video");
        worker.start();
    }

    static boolean retry(Exception cause, int attempt, boolean changed) {
        return attempt < 3 && (changed || attempt > 0) && cause instanceof IOException
                && !(cause instanceof javax.net.ssl.SSLException)
                && !(cause instanceof WirelessAdb.InterruptedReply)
                && !ShareNetwork.reason(cause).equals("ADB authorization required");
    }

    static boolean retryNegotiation(IOException failure, boolean pinned, int retries) {
        return pinned && retries < 2 && (failure instanceof WirelessAdb.InterruptedReply
                || failure instanceof javax.net.ssl.SSLHandshakeException
                && WirelessAdb.classify(failure) == WirelessAdb.Failure.INTERRUPTED);
    }

    // Only consult discovery for an unreachable TCP endpoint. An interrupted
    // handshake must retry the same verified identity, never legacy ADB.
    private AdbConnection connectVideo(String host, int port, boolean wireless) throws Exception {
        int endpoint = port;
        int retries = 0;
        while (true) {
            try {
                AdbConnection adb = LocalAdb.connect(app, host, socket, endpoint, wireless);
                if (endpoint != port) {
                    target.putExtra("adbPort", endpoint);
                    app.getSharedPreferences("direct", Context.MODE_PRIVATE).edit()
                            .putInt(SharingDevices.key(host) + "TlsPort", endpoint).apply();
                }
                return adb;
            } catch (IOException failure) {
                if (!wireless || closed) throw failure;
                if (retryNegotiation(failure, WirelessAdb.pinned(app, host), retries)) {
                    disconnect();
                    AppLog.event(app, "Direct video · retry interrupted "
                            + (failure instanceof WirelessAdb.InterruptedReply ? "ADB reply" : "TLS")
                            + " with saved identity · attempt=" + (++retries));
                    Thread.sleep(700L * retries);
                } else if (endpoint == port && !socket.isConnected()
                        && (failure instanceof ConnectException || failure instanceof java.net.SocketTimeoutException)) {
                    endpoint = SharingDevices.refresh(app, host, port);
                    if (closed || endpoint == port) throw failure;
                    disconnect();
                    AppLog.event(app, "Direct video · retry discovered connection port");
                } else throw failure;
                if (closed) throw failure;
                socket = new Socket();
                if (closed) throw failure;
            }
        }
    }

    private void receiveScreen(Surface surface, MirrorPreview.Listener listener) throws Exception {
        AudioInvite invite = ScreenPanel.parse(target.getStringExtra("screenInvite"));
        try (Socket client = Link.socket(invite.pin)) {
            socket = client;
            if (closed) return;
            ShareNetwork.connect(app, client, invite.address, invite.port, 5000);
            client.setTcpNoDelay(true);
            client.setSoTimeout(10000);
            ((javax.net.ssl.SSLSocket)client).startHandshake();
            OutputStream out = client.getOutputStream();
            out.write(invite.request());
            DataInputStream data = new DataInputStream(new BufferedInputStream(client.getInputStream()));
            if (data.readInt() != 0x63707631) throw new IOException("Unexpected video protocol");
            client.setSoTimeout(0);
            transport = "Screen share · TCP · TLS";
            stage = "viewing";
            // The sender accepts only rate requests, never device input.
            Thread rates = new Thread(() -> {
                try {
                    int sent = 0;
                    while (!closed && !Thread.interrupted()) {
                        int rate = requested;
                        if (rate != sent) {
                            out.write(rate);
                            sent = rate;
                        }
                        Thread.sleep(250);
                    }
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (IOException ended) { disconnect(); }
            }, "screen-rate");
            rates.start();
            try { decode(data, surface, listener); }
            finally { rates.interrupt(); }
        }
    }

    private String stage;
    private volatile TcpVideo channel;
    private boolean fallback;
    private boolean rtc;
    private volatile boolean directTcp;

    private String stream(Surface surface, BlockingQueue<String> events, MirrorPreview.Listener listener) throws Exception {
        rtc = !fallback && encrypted() && app.getSharedPreferences("direct", Context.MODE_PRIVATE).getBoolean("rtcVideo", false);
        while (true) try {
            directTcp = !rtc && !fallback && encrypted();
            if (!directTcp) requested = Math.min(requested, VideoMode.QUALITY.mbps);
            return runStream(surface, events, listener);
        } catch (IOException failure) {
            if (closed || Thread.currentThread().isInterrupted()) throw failure;
            if (!(failure instanceof QueuedVideo)) {
                if (channel == null) throw failure;
                fallback = !rtc;
                rtc = false;
                AppLog.event(app, "Direct video · " + (fallback ? "TCP " : "WebRTC ") + stage + " failed · "
                        + failure.getClass().getSimpleName() + " · falling back to " + (fallback ? "ADB" : "TCP"));
            }
            disconnect();
            channel = null;
            lockChanged.accept(null);
            listener.reconnecting();
            events.clear();
            socket = new Socket();
            if (closed) return "";
        } finally { channel = null; }
    }

    private String runStream(Surface surface, BlockingQueue<String> events, MirrorPreview.Listener listener) throws Exception {
        dimensions = "";
        resetEncoder = false;
        stage = "connection";
        String host = target.getStringExtra("tvAddress");
        if (closed || host == null || host.isEmpty() || !MirrorPreview.remote(host)) return "Choose another device.";
        int port = target.getIntExtra("adbPort", 0);
        boolean wireless = target.getBooleanExtra("adbWireless", true);
        try (AdbConnection adb = connectVideo(host, port, wireless)) {
            if (closed) return "";
            stage = "server startup";
            String id = String.format(Locale.ROOT, "%08x", new java.security.SecureRandom().nextInt(Integer.MAX_VALUE));
            String path = "/data/local/tmp/cpyshare-video-" + id + ".jar";
            LocalAdb.upload(app, adb, path, "direct-server.jar");
            String command = "shell:trap 'if [ -n \"$child\" ]; then kill \"$child\" 2>/dev/null; fi; rm -f "
                    + path + "' EXIT; trap 'exit 1' HUP TERM INT; CLASSPATH=" + path
                    + " app_process / com.genymobile.scrcpy.Server 5.0.1 scid=" + id
                    + " tunnel_forward=true audio=false video_codec=h264 " + mode.options(requested)
                    + " control=true clipboard_autosync=false send_device_meta=false send_dummy_byte=false"
                    + " cleanup=false power_on=false & child=$!; wait \"$child\"; child=";
            String address = "localabstract:scrcpy_" + id;
            try (AdbStream shell = adb.open(command);
                 TcpVideo direct = wireless && !fallback ? (rtc ? new RtcVideo() : new TcpVideo()) : null;
                 AdbStream video = direct == null ? awaitVideo(adb, shell, address) : null) {
                channel = direct;
                stage = "relay setup";
                Socket session = socket;
                // Bound the ADB helper startup too, including a stalled port reply.
                Thread timeout = new Thread(() -> {
                    try {
                        Thread.sleep(rtc ? 45000 : 8000);
                        direct.cancel();
                        session.close();
                    } catch (InterruptedException | IOException ignored) {}
                }, "video-setup-timeout");
                if (direct != null) timeout.start();
                try {
                    DataInputStream data = direct == null
                            ? new DataInputStream(LocalAdb.reader(video, null))
                            : direct.open(app, adb, session, id);
                    try (AdbStream input = adb.open(address)) {
                        if (data.readInt() != 0x68323634) throw new IOException("H264 unavailable");
                        timeout.interrupt();
                        if (direct != null) direct.ready();
                        transport = direct == null ? (wireless ? "ADB · TLS" : "Legacy ADB · unencrypted")
                                : rtc ? "WebRTC · DTLS" : "TCP · TLS";
                        AppLog.event(app, "Direct video · " + transport);
                        play(surface, events, listener, adb, id, input, data, session);
                    }
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    if (rtc && !closed && !(e instanceof QueuedVideo)) AppLog.event(app, "WebRTC · " + e.getClass().getSimpleName()
                            + (e.getStackTrace().length == 0 ? "" : " at " + e.getStackTrace()[0]));
                    if (direct == null || e instanceof IOException) throw e;
                    throw new IOException("Video relay failed", e);
                } finally { timeout.interrupt(); }
            }
        }
        return "Video ended.";
    }

    private void play(Surface surface, BlockingQueue<String> events, MirrorPreview.Listener listener,
                      AdbConnection adb, String id, AdbStream input, DataInputStream data, Socket session) throws Exception {
        stage = "playback";
        socket.setSoTimeout(0); // An idle screen may produce no video frames.
        Thread controls = new Thread(() -> control(input, events, session), "direct-video-input");
        Thread lock = new Thread(() -> watchLock(adb, id, session), "direct-lock");
        lock.start();
        controls.start();
        mixerConnection = adb;
        rotation = new RemoteRotation(app, adb);
        try { decode(data, surface, listener); }
        finally { rotation = null; mixerConnection = null; lock.interrupt(); controls.interrupt(); }
    }

    private AdbStream awaitVideo(AdbConnection adb, AdbStream shell, String address) throws Exception {
        for (int i = 0; i < 80 && !closed && !shell.isClosed(); i++) {
            Thread.sleep(100);
            try { return adb.open(address); }
            catch (ConnectException waiting) { /* scrcpy is still binding its socket */ }
        }
        throw new IOException("Video unavailable");
    }

    static int[] dimensions(long header, int height) throws IOException {
        int width = (int)header;
        if (header >= 0 || width < 1 || height < 1 || width > 8192 || height > 8192)
            throw new IOException("Invalid video dimensions");
        return new int[]{width, height};
    }

    private void decode(DataInputStream data, Surface surface, MirrorPreview.Listener listener) throws Exception {
        MediaCodec codec = null;
        Thread drain = null;
        boolean firstPacket = true;
        byte[] bytes = new byte[0];
        try {
            while (!closed) {
                long flags = data.readLong();
                int size = data.readInt();
                // scrcpy 5 sends a new 12-byte session header on rotation.
                if (flags < 0) {
                    int[] dim = dimensions(flags, size);
                    synchronized (this) {
                        dimensions = dim[0] + " × " + dim[1];
                        started = android.os.SystemClock.elapsedRealtime();
                        receivedBytes = frames = 0;
                        backlog.newSession();
                        previousPacket = windowBytes = maxLag = maxGap = 0;
                        adaptive = new VideoMode.Rate(requested);
                    }
                    release(drain, codec);
                    codec = null;
                    drain = null;
                    codec = MediaCodec.createDecoderByType("video/avc");
                    codec.configure(MediaFormat.createVideoFormat("video/avc", dim[0], dim[1]), surface, null, 0);
                    codec.start();
                    if (android.os.Build.VERSION.SDK_INT >= 30) {
                        try {
                            if (codec.getCodecInfo().getCapabilitiesForType("video/avc")
                                    .isFeatureSupported(android.media.MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
                                android.os.Bundle params = new android.os.Bundle();
                                params.putInt(MediaCodec.PARAMETER_KEY_LOW_LATENCY, 1);
                                codec.setParameters(params);
                                AppLog.event(app, "Direct video · low latency decoder enabled");
                            }
                        } catch (RuntimeException unsupported) {
                            AppLog.event(app, "Direct video · standard decoder fallback");
                        }
                    }
                    MediaCodec decoder = codec;
                    drain = new Thread(() -> render(decoder), "direct-video-render");
                    drain.start();
                    listener.size(dim[0], dim[1]);
                    AppLog.event(app, "Direct video H264 " + dim[0] + "x" + dim[1]);
                    continue;
                }
                if (codec == null || size < 1 || size > 8388608) throw new IOException("Invalid video packet");
                if (bytes.length < size) bytes = new byte[Math.max(size, 65536)];
                data.readFully(bytes, 0, size);
                boolean config = (flags & (1L << 62)) != 0;
                long pts = flags & ((1L << 61) - 1);
                if (!config && !received(size, pts, (flags & (1L << 61)) != 0)) continue;
                int index;
                do {
                    if (closed || !drain.isAlive()) return;
                    index = codec.dequeueInputBuffer(20000);
                } while (index < 0);
                codec.getInputBuffer(index).put(bytes, 0, size);
                if (!config && firstPacket) {
                    AppLog.event(app, "Direct video · first encoded frame bytes=" + size);
                    firstPacket = false;
                }
                codec.queueInputBuffer(index, 0, size, pts,
                        config ? MediaCodec.BUFFER_FLAG_CODEC_CONFIG : 0);
            }
        } finally { release(drain, codec); }
    }

    private static void release(Thread drain, MediaCodec codec) {
        if (drain != null) {
            drain.interrupt();
            while (drain.isAlive()) {
                try { drain.join(); } catch (InterruptedException ignored) {}
            }
        }
        if (codec != null) codec.release();
    }

    private void render(MediaCodec codec) {
        try {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean first = true;
            while (!closed && !Thread.currentThread().isInterrupted()) {
                int index = codec.dequeueOutputBuffer(info, 20000);
                if (index >= 0) {
                    // Skip stale decoded frames only. Keep all encoded references
                    // and never wait for another frame on a static screen.
                    if (mode != VideoMode.QUALITY) {
                        for (int skipped = 0; skipped < 4; skipped++) {
                            int newer = codec.dequeueOutputBuffer(info, 0);
                            if (newer < 0) break;
                            codec.releaseOutputBuffer(index, false);
                            index = newer;
                        }
                    }
                    codec.releaseOutputBuffer(index, true);
                    synchronized (this) { frames++; }
                    if (first) AppLog.event(app, "Direct video · first frame submitted");
                    first = false;
                }
            }
        } catch (RuntimeException error) {
            if (!closed) AppLog.event(app, "Direct video decoder · " + error.getClass().getSimpleName());
            disconnect();
        }
    }

    private void control(AdbStream input, BlockingQueue<String> events, Socket session) {
        Touch touch = new Touch();
        int sent = 0;
        ByteArrayOutputStream batch = new ByteArrayOutputStream(2560);
        long nextLog = 0, maxWrite = 0;
        int maxPending = 0, inputs = 0, writes = 0;
        try {
            while (!closed) {
                int rate = requested;
                if (rate != sent) {
                    input.write(new byte[]{(byte)(100 + rate)});
                    sent = rate;
                }
                if (resetEncoder) {
                    resetEncoder = false;
                    input.write(new byte[]{17}); // scrcpy TYPE_RESET_VIDEO, fresh config + keyframe
                }
                String event = events.poll(250, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (event == null) continue;
                // Each ADB write can wait for the preceding acknowledgement.
                // Pack already queued events in order, never delay a fresh tap.
                batch.reset();
                maxPending = Math.max(maxPending, 1 + events.size());
                for (int i = 0; i < 16; i++) {
                    if ("end".equals(event)) return;
                    batch.write(touch.encode(event));
                    inputs++;
                    if (i == 15 || (event = events.poll()) == null) break;
                }
                if (batch.size() == 0) continue;
                long before = android.os.SystemClock.elapsedRealtime();
                input.write(batch.toByteArray());
                long now = android.os.SystemClock.elapsedRealtime();
                writes++;
                maxWrite = Math.max(maxWrite, now - before);
                if (now >= nextLog) {
                    AppLog.event(app, "Direct video input · events=" + inputs + " · writes=" + writes
                            + " · peakPending=" + maxPending + " · maxWriteMs=" + maxWrite);
                    nextLog = now + 3000;
                    inputs = writes = maxPending = 0;
                    maxWrite = 0;
                }
            }
        } catch (Exception error) {
            if (!closed && !(error instanceof InterruptedException)) {
                AppLog.event(app, "Direct video input · " + error.getClass().getSimpleName());
                if (session == socket) disconnect();
                try { session.close(); } catch (IOException ignored) {}
            }
        }
    }

    static final class Touch {
        private final java.util.Map<Integer, byte[]> releases = new java.util.LinkedHashMap<>();

        static int remoteKey(String event) {
            switch (event) {
                case "Up": return android.view.KeyEvent.KEYCODE_DPAD_UP;
                case "Down": return android.view.KeyEvent.KEYCODE_DPAD_DOWN;
                case "Left": return android.view.KeyEvent.KEYCODE_DPAD_LEFT;
                case "Right": return android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
                case "Select": return android.view.KeyEvent.KEYCODE_DPAD_CENTER;
                case "PlayPause": return android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
                case "Play": return android.view.KeyEvent.KEYCODE_MEDIA_PLAY;
                case "Pause": return android.view.KeyEvent.KEYCODE_MEDIA_PAUSE;
                default: return 0;
            }
        }

        byte[] encode(String event) {
            int key = remoteKey(event);
            if (key == 0) key = "Home".equals(event) ? 3 : "Back".equals(event) ? 4 : "Recents".equals(event) ? 187 :
                    "Power".equals(event) ? android.view.KeyEvent.KEYCODE_POWER : 0;
            if (key != 0) {
                ByteBuffer b = ByteBuffer.allocate(28);
                for (int action = 0; action < 2; action++)
                    b.put((byte)0).put((byte)action).putInt(key).putInt(0).putInt(0);
                return b.array();
            }
            ByteBuffer b = ByteBuffer.allocate(32 * 5);
            if ("cancel".equals(event)) {
                for (byte[] up : releases.values()) b.put(up);
                releases.clear();
            } else {
                String[] parts = event.split(" ");
                int raw = Integer.parseInt(parts[0]), action = raw & 255;
                int w = Integer.parseInt(parts[1]), h = Integer.parseInt(parts[2]);
                for (int i = 3; i < parts.length; i += 3) {
                    if (action != 2 && (i - 3) / 3 != (raw >> 8)) continue;
                    int id = Integer.parseInt(parts[i]);
                    int x = Math.min(w - 1, Integer.parseInt(parts[i+1]) * w / 10000);
                    int y = Math.min(h - 1, Integer.parseInt(parts[i+2]) * h / 10000);
                    int type = action == 5 ? 0 : action == 6 ? 1 : action;
                    byte[] packet = ByteBuffer.allocate(32).put((byte)2).put((byte)type).putLong(id)
                            .putInt(x).putInt(y).putShort((short)w).putShort((short)h)
                            .putShort((short)(type == 1 ? 0 : -1)).putInt(0).putInt(0).array();
                    b.put(packet);
                    if (type == 1) releases.remove(id);
                    else {
                        packet[1] = 1;
                        packet[22] = packet[23] = 0;
                        releases.put(id, packet);
                    }
                }
            }
            return java.util.Arrays.copyOf(b.array(), b.position());
        }
    }

    private void disconnect() {
        TcpVideo direct = channel;
        if (direct != null) direct.cancel();
        try { socket.close(); } catch (IOException ignored) {} }

    void close() {
        closed = true;
        if (worker != null) worker.interrupt();
        new Thread(this::disconnect, "direct-video-close").start();
    }
}
