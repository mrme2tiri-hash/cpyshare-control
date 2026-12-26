package local.tablet.companion;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.*;
import android.os.*;
import java.io.*;
import java.net.InetAddress;
import java.net.Inet4Address;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import javax.net.ssl.SSLSocket;

/** Independent of PC Audio Share and the remote-control session. */
public final class DirectAudioService extends Service {
    static final String CHANNEL = "direct-audio";
    static volatile boolean active;
    static volatile String status = "", invitation = "";
    static volatile long lastSignal;
    static volatile String stats = "";
    private PowerManager.WakeLock cpu;
    static volatile boolean receiving, quality, reduceClicks;
    static volatile int channels;
    static volatile boolean paused, cinema;
    static volatile String captureStats = "";
    private CapturePcm.Mode captureMode;
    static volatile int occupied, ready;
    static volatile String notice = "";
    private DirectPlayer player;
    private final Peer[] slots = new Peer[2]; // Owned by the main thread.
    private volatile Peer[] outputs = new Peer[0];
    private boolean capturing;
    private volatile long publishedEpoch;

    private static final class Peer {
        final int index;
        final PcmQueue queue;
        final AudioTiming arrivals = new AudioTiming();
        volatile long slowWrites;
        volatile AudioServer server;
        volatile Socket connection;
        volatile boolean closed;
        volatile boolean connected;
        String stats = "";
        Peer(int index, boolean receiving, boolean large) {
            this.index = index;
            queue = receiving ? new PcmQueue(112, LivePcm.BLOCK_BYTES)
                    : large ? new PcmQueue(48, PcmQueue.BYTES) : new PcmQueue();
        }

        void close() {
            closed = true;
            queue.close();
            new Thread(() -> {
                AudioServer endpoint = server;
                if (endpoint != null) endpoint.close();
                Socket socket = connection;
                if (socket != null) try { socket.close(); } catch (IOException ignored) { }
            }, "direct-close").start();
        }
    }
    private volatile boolean stopped;
    private MediaProjection projection;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public IBinder onBind(Intent intent) { return null; }

    private Notification notification(String text) {
        if (player != null) return player.notification(paused, text);
        Intent destination = new Intent(this, DirectAudioActivity.class);
        PendingIntent open = PendingIntent.getActivity(this, 0,
            destination.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 0,
            new Intent(this, DirectAudioService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("cpyshare · Direct audio").setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
    }

    void startPlayer() {
        paused = false;
        player = new DirectPlayer(this);
    }

    void setPaused(boolean value) {
        if (stopped || player == null || paused == value) return;
        paused = value;
        if (value) {
            publishedEpoch++;
            for (Peer peer : slots) if (peer != null) peer.queue.clear();
        }
        player.publish(value);
        announce();
    }

    private void announce() {
        getSystemService(NotificationManager.class).notify(2, notification(status));
    }

    static int freeSlot(int mask) {
        return mask == 3 ? -1 : (mask & 1) == 0 ? 0 : 1;
    }

    private void refreshPeers() {
        int mask = 0, live = 0;
        StringBuilder details = new StringBuilder();
        java.util.ArrayList<Peer> targets = new java.util.ArrayList<>(2);
        for (Peer peer : slots) {
            if (peer == null) continue;
            mask |= 1 << peer.index;
            if (peer.connected) {
                live |= 1 << peer.index;
                targets.add(peer);
            }
            if (!peer.stats.isEmpty()) {
                if (details.length() > 0) details.append("\n");
                if (slots[0] != null && slots[1] != null) details.append(peer.index + 1).append(" · ");
                details.append(peer.stats);
            }
        }
        occupied = mask;
        ready = live;
        stats = details.toString();
        if (!receiving && outputs.length != targets.size()) outputs = targets.toArray(new Peer[0]);
        if (live != 0) {
            String count = live == 3 ? "2" : "1";
            String next = receiving ? "Receiving · " + count + (live == 3 ? " sources" : " source")
                    + " · " + (cinema ? "Cinema" : quality ? "Quality" : "Low latency")
                    : "Sending · " + count + (live == 3 ? " listeners" : " listener");
            if (live != mask) next += " · Connecting…";
            if (!status.equals(next)) {
                status = next;
                announce();
            }
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        String action = intent == null ? null : intent.getAction();
        if (action == null || "stop".equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if ("play".equals(action) || "pause".equals(action)) {
            if (player != null) setPaused("pause".equals(action));
            else if (!active) stopSelf();
            return START_NOT_STICKY;
        }
        if ("remove".equals(action) || "add".equals(action)) {
            if (!active) stopSelf();
            else if ("remove".equals(action)) {
                int index = intent.getIntExtra("slot", -1);
                if (index >= 0 && index < slots.length && slots[index] != null)
                    finishPeer(slots[index], "");
            } else if (ready != 0 && occupied != 3 && receiving == intent.hasExtra("invite")) {
                startPeer(intent, true);
            }
            return START_NOT_STICKY;
        }
        if (active) return START_NOT_STICKY;
        if (!"send".equals(action) && !"receive".equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        notice = "";
        paused = false;
        lastSignal = 0;
        stats = "";
        android.content.SharedPreferences prefs = getSharedPreferences("direct", MODE_PRIVATE);
        captureStats = "";
        captureMode = CapturePcm.Mode.from(prefs.getString("captureMode", ""));
        cinema = prefs.getBoolean("cinema", false);
        quality = prefs.getBoolean("quality", true);
        reduceClicks = prefs.getBoolean("clicks", false);
        channels = prefs.getInt("channels", ListeningPcm.STEREO);
        active = true;
        boolean send = "send".equals(intent.getAction());
        receiving = !send;
        status = send ? "Preparing a private invite…" : "Connecting…";
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Direct audio", NotificationManager.IMPORTANCE_LOW));
            if (!send) startPlayer();
            startForeground(2, notification(status), send ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            if (send) {
                Intent grant = intent.getParcelableExtra("grant");
                projection = getSystemService(MediaProjectionManager.class)
                        .getMediaProjection(Activity.RESULT_OK, grant);
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override public void onStop() { if (!stopped) { status = "Android ended capture. Start sharing again to approve."; stopSelf(); } }
                }, main);
            }
        } catch (RuntimeException error) {
            status = "Android denied capture or playback. Try again from the app.";
            stopSelf();
            return START_NOT_STICKY;
        }
        if (getSharedPreferences("direct", MODE_PRIVATE).getBoolean("awake", false)) {
            try {
                cpu = getSystemService(PowerManager.class).newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "cpyshare:direct-audio");
                cpu.acquire(4 * 60 * 60 * 1000L);
            } catch (RuntimeException unavailable) { cpu = null; }
        }
        startPeer(intent, false);
        return START_NOT_STICKY;
    }

    private static void audioPriority() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); }
        catch (SecurityException ignored) {}
    }

    private void startPeer(Intent intent, boolean additional) {
        int index = freeSlot(occupied);
        if (index < 0 || stopped) return;
        Peer peer = new Peer(index, receiving, captureMode == CapturePcm.Mode.CINEMA);
        slots[index] = peer;
        notice = "";
        refreshPeers();
        boolean send = !receiving;
        boolean reconnect = !additional && intent.getBooleanExtra("saved", false);
        boolean bridge = intent.getBooleanExtra("savedBridge", false);
        String tv = intent.getStringExtra("tvAddress");
        int minutes = additional ? 0 : intent.getIntExtra("minutes", 0);
        new Thread(() -> {
            audioPriority();
            String result = "Stream ended.";
            try {
                AudioInvite saved = reconnect ? AudioPair.load(this, send) : null;
                if (send) sendAudio(peer, minutes, saved);
                else if (tv != null) {
                    try (Socket socket = new Socket()) {
                        peer.connection = socket;
                        if (!stopped && !peer.closed)
                            LocalAdb.listen(this, tv, socket, input -> playPcm(peer, input));
                    }
                } else {
                    AudioInvite code = bridge ? SavedBridge.load(this) : reconnect ? saved : new AudioInvite(intent.getStringExtra("invite"));
                    if (code.minutes != minutes) throw new IOException("Unexpected pairing request");
                    receiveAudio(peer, code, reconnect, intent.getBooleanExtra("pcSpeakers", false));
                }
            } catch (SocketTimeoutException timeout) {
                result = send && !peer.connected ? "Invite expired. Try again." : "Connection timed out.";
            } catch (Exception error) {
                result = peer.connected ? "Device disconnected."
                        : tv != null ? "Wake the TV, check ADB debugging and authorize this phone. Android 11+ required."
                        : bridge ? "Check that the PC is signed in, the TV is awake and both addresses are unchanged."
                        : reconnect ? "Saved connection failed. Check Wi-Fi and expiry or pair again."
                        : minutes > 0 ? "Pairing failed. Check Wi-Fi and device storage."
                        : send ? "Check Wi-Fi and Android capture permission."
                        : "Connection failed. Check Wi-Fi and use a fresh invite.";
            } finally {
                final String message = result;
                main.post(() -> finishPeer(peer, message));
            }
        }, "direct-peer-" + index).start();
    }

    private void finishPeer(Peer peer, String message) {
        if (stopped || slots[peer.index] != peer) return;
        if (!peer.connected) invitation = "";
        slots[peer.index] = null;
        peer.close();
        refreshPeers();
        if (ready == 0) {
            status = message.isEmpty() ? "Stopped." : message;
            stopSelf();
        } else {
            notice = message;
        }
    }

    private void connected(Peer peer) {
        main.post(() -> {
            if (stopped || peer.closed) return;
            peer.connected = true;
            invitation = "";
            refreshPeers();
            if (!receiving && !capturing) {
                capturing = true;
                new Thread(this::captureAudio, "direct-capture").start();
            }
        });
    }

    private InetAddress localAddress() throws IOException {
        ConnectivityManager manager = getSystemService(ConnectivityManager.class);
        Network activeNetwork = manager.getActiveNetwork();
        NetworkCapabilities caps = manager.getNetworkCapabilities(activeNetwork);
        LinkProperties network = manager.getLinkProperties(activeNetwork);
        if (network != null && caps != null && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))) {
            for (LinkAddress link : network.getLinkAddresses()) {
                InetAddress address = link.getAddress();
                if (address instanceof Inet4Address && address.isSiteLocalAddress()) return address;
            }
        }
        throw new IOException("Private Wi-Fi required.");
    }

    static boolean hasSignal(byte[] pcm, int count) {
        // Ignore dither and very quiet noise below about -60 dBFS.
        for (int i = 0; i + 1 < count; i += 2) {
            int sample = (pcm[i] & 255) | (pcm[i + 1] << 8);
            if (Math.abs(sample) >= 33) return true;
        }
        return false;
    }

    private void sendAudio(Peer peer, int minutes, AudioInvite saved) throws Exception {
        try (AudioServer endpoint = new AudioServer(localAddress(), minutes, saved)) {
            peer.server = endpoint;
            if (stopped || peer.closed) return;
            main.post(() -> {
                if (stopped || peer.closed) return;
                invitation = endpoint.invite;
                if (ready == 0) {
                    status = saved == null ? "Waiting for a listener · 2 minutes"
                            : "Waiting for saved receiver · Tap Listen within 2 minutes";
                    announce();
                }
            });
            try (Socket client = endpoint.accept()) {
                peer.connection = client;
                if (stopped || peer.closed) return;
                if (saved != null && AudioPair.expiry(this, true) == 0) throw new IOException("Expired");
                OutputStream out = client.getOutputStream();
                if (minutes > 0) {
                    // Only the authenticated listener learns the new reconnect token.
                    byte[] token = new byte[16];
                    new java.security.SecureRandom().nextBytes(token);
                    client.setSoTimeout(6000);
                    out.write(new byte[]{'P','A','I','R'});
                    out.write(token);
                    if (client.getInputStream().read() != 1) throw new IOException("Pairing declined");
                    AudioPair.save(this, true, new AudioInvite(endpoint.invite), AudioServer.hex(token));
                }
                out.write(new byte[]{'P','C','M','1'});
                client.setSoTimeout(0);
                // End promptly when the receiver disconnects, even during silence.
                new Thread(() -> {
                    try { client.getInputStream().read(); } catch (IOException ignored) { }
                    peer.queue.close();
                    try { client.close(); } catch (IOException ignored) { }
                }, "direct-close").start();
                connected(peer);
                byte[] packet = new byte[PcmQueue.BYTES];
                while (!stopped && !peer.closed) {
                    int n = peer.queue.take(packet);
                    if (n < 0) break;
                    long before = SystemClock.elapsedRealtime();
                    out.write(packet, 0, n);
                    if (SystemClock.elapsedRealtime() - before > 25) peer.slowWrites++;
                }
            }
        }
    }

    private void captureAudio() {
        audioPriority();
        try {
            AudioPlaybackCaptureConfiguration capture =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
            CapturePcm pcm = new CapturePcm(captureMode);
            int mask = captureMode.channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
            AudioFormat format = new AudioFormat.Builder().setSampleRate(captureMode.rate)
                    .setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
            int minimum = AudioRecord.getMinBufferSize(captureMode.rate, mask, AudioFormat.ENCODING_PCM_16BIT);
            AudioRecord record = new AudioRecord.Builder().setAudioPlaybackCaptureConfig(capture)
                    .setAudioFormat(format).setBufferSizeInBytes(captureMode.bufferBytes(minimum)).build();
            try {
                if (record.getChannelCount() != captureMode.channels || record.getSampleRate() != captureMode.rate)
                    throw new IOException("Unexpected capture format");
                record.startRecording();
                if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                    throw new IOException("Capture denied.");
                AudioTiming timing = new AudioTiming();
                long nextStats = 0;
                while (!stopped) {
                    int n = record.read(pcm.input, 0, pcm.input.length, AudioRecord.READ_BLOCKING);
                    long now = SystemClock.elapsedRealtime();
                    timing.read(now);
                    int bytes = pcm.convert(n);
                    if (hasSignal(pcm.output, bytes)) lastSignal = now;
                    Peer[] listeners = outputs;
                    for (Peer peer : listeners) peer.queue.offer(pcm.output, bytes);
                    if (now >= nextStats) {
                        StringBuilder report = new StringBuilder("Capture · ").append(captureMode.label)
                                .append(" · ").append(timing.summary())
                                .append("\nLarge jumps · ").append(captureMode.channels == 1 ? "Mono " : "L ")
                                .append(pcm.jumpsL);
                        if (captureMode.channels == 2) report.append(" · R ").append(pcm.jumpsR);
                        for (Peer peer : listeners) {
                            report.append("\nSend ").append(peer.index + 1).append(" · Slow writes ")
                                    .append(peer.slowWrites).append(" · Dropped frames ")
                                    .append(peer.queue.droppedFrames());
                        }
                        main.post(() -> { if (!stopped) captureStats = report.toString(); });
                        nextStats = now + 1000;
                    }
                }
            } finally { record.release(); }
        } catch (Exception failure) {
            main.post(() -> {
                if (stopped) return;
                status = captureMode == CapturePcm.Mode.STANDARD
                        ? "Capture ended. Check permission and start sharing again."
                        : captureMode.label + " capture failed. Try Standard and approve capture again.";
                stopSelf();
            });
        }
    }

    private void readNetwork(Peer peer, DataInputStream input) {
        audioPriority();
        byte[] data = new byte[LivePcm.BLOCK_BYTES];
        try {
            while (!stopped && !peer.closed) {
                input.readFully(data);
                peer.arrivals.read(SystemClock.elapsedRealtime());
                if (!paused) peer.queue.offer(data, data.length);
            }
        } catch (IOException ended) {
            // Closing the queue wakes playback, including while paused or priming.
        } finally { peer.queue.close(); }
    }

    private static void writeCinema(AudioTrack track, byte[] block) throws IOException {
        int offset = 0;
        while (offset < block.length) {
            int n = track.write(block, offset, block.length - offset, AudioTrack.WRITE_BLOCKING);
            if (n <= 0 || n % LivePcm.FRAME_BYTES != 0) throw new IOException("Playback stopped");
            offset += n;
        }
    }

    private void receiveAudio(Peer peer, AudioInvite invite, boolean reconnect, boolean speakers) throws Exception {
        try (SSLSocket client = (SSLSocket)Link.socket(invite.pin)) {
            peer.connection = client;
            if (stopped || peer.closed) return;
            client.connect(new InetSocketAddress(invite.address, invite.port), 4000);
            client.setSoTimeout(6000);
            client.setTcpNoDelay(true);
            client.startHandshake();
            if (invite.bridge) client.setSoTimeout(25000);
            if (reconnect && AudioPair.expiry(this, false) == 0) throw new IOException("Expired");
            client.getOutputStream().write(invite.request());
            if (invite.bridge) client.getOutputStream().write(speakers ? 1 : 0);
            DataInputStream input = new DataInputStream(client.getInputStream());
            if (invite.enroll) {
                if (input.readInt() != 0x50414952) throw new IOException("Missing bridge pairing");
                byte[] token = new byte[16];
                input.readFully(token);
                SavedBridge.save(this, invite, token);
                client.getOutputStream().write(1);
            }
            if (invite.minutes > 0) {
                if (input.readInt() != 0x50414952) throw new IOException("Missing pairing response");
                byte[] token = new byte[16];
                input.readFully(token);
                AudioPair.save(this, false, invite, AudioServer.hex(token));
                client.getOutputStream().write(1);
            }
            if (input.readInt() != 0x50434d31) throw new IOException("Invalid format");
            if (invite.bridge) client.setSoTimeout(6000);
            playPcm(peer, input);
        }
    }

    private void playPcm(Peer peer, DataInputStream input) throws Exception {
        AudioTrack track = SpeakerService.openTrack(QualityPcm.MAX_FRAMES);
        try {
            ListeningPcm.Output output = new ListeningPcm.Output() {
                public int write(byte[] pcm, int bytes) {
                    return track.write(pcm, 0, bytes, AudioTrack.WRITE_NON_BLOCKING);
                }
                public int underruns() { return track.getUnderrunCount(); }
                public void setBufferFrames(int frames) { track.setBufferSizeInFrames(frames); }
                public void start() { track.play(); }
                public void flush() { track.flush(); }
                public void pause() { track.pause(); }
            };
            ListeningPcm player = new ListeningPcm(output);
            byte[] data = new byte[LivePcm.BLOCK_BYTES];
            connected(peer);
            new Thread(() -> readNetwork(peer, input), "direct-read-" + peer.index).start();
            long nextStats = 0, epoch = publishedEpoch;
            float gain = 1f;
            boolean previous = quality, movie = cinema, priming = true;
            int lastUnderruns = output.underruns();
            while (!stopped && !peer.closed) {
                long current = publishedEpoch;
                boolean selected = cinema;
                if (epoch != current || movie != selected) {
                    track.pause();
                    track.flush();
                    peer.queue.clear();
                    player = new ListeningPcm(output);
                    movie = selected;
                    priming = true;
                    epoch = current;
                    nextStats = 0;
                }
                int bytes = peer.queue.poll(data, movie && priming ? PcmQueue.CINEMA_PRIME : 1);
                if (bytes < 0) throw new EOFException("Stream ended");
                if (bytes == 0 || paused || epoch != publishedEpoch || movie != cinema) continue;
                float volume = (ready | (1 << peer.index)) == 3 ? 0.5f : 1f;
                if (gain != volume) { track.setVolume(volume); gain = volume; }
                long now = SystemClock.elapsedRealtime();
                boolean mode = quality;
                if (movie) {
                    // The independent reader absorbs bursts while AudioTrack paces writes.
                    player.process(data, channels, reduceClicks);
                    if (priming) {
                        track.setBufferSizeInFrames(1152);
                        writeCinema(track, data);
                        track.play();
                        priming = false;
                        lastUnderruns = output.underruns();
                    } else {
                        writeCinema(track, data);
                        int underruns = output.underruns();
                        if (underruns > lastUnderruns && peer.queue.depth() < 4) {
                            track.pause();
                            priming = true;
                        }
                        lastUnderruns = underruns;
                    }
                } else player.play(data, now, mode, channels, reduceClicks);
                if (mode != previous || now >= nextStats) {
                    previous = mode;
                    String metrics = "Network · " + peer.arrivals.summary()
                            + " · Queue " + Math.round(peer.queue.depth() * 128 / 48f)
                            + " ms · Lost frames " + peer.queue.droppedFrames()
                            + "\nOutput · " + Math.round(track.getBufferSizeInFrames() / 48f)
                            + " ms · Underruns " + output.underruns()
                            + (!movie && mode ? " · Dropped frames " + player.droppedFrames() : "")
                            + (reduceClicks ? " · Samples smoothed " + player.repaired() : "");
                    main.post(() -> {
                        if (stopped || peer.closed) return;
                        peer.stats = metrics;
                        refreshPeers();
                    });
                    nextStats = now + 1000;
                }
            }
        } finally { track.release(); }
    }

    @Override public void onDestroy() {
        stopped = true;
        for (Peer peer : slots) if (peer != null) peer.close();
        if (player != null) {
            player.release();
            player = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        captureStats = "";
        ready = occupied = 0;
        paused = false;
        notice = "";
        receiving = false;
        active = false;
        invitation = "";
        if (status.startsWith("Sending") || status.startsWith("Receiving") || status.contains("…")
                || status.startsWith("Waiting")) status = "Stopped.";
        stats = "";
        if (cpu != null && cpu.isHeld()) cpu.release();
        if (projection != null) projection.stop();
        super.onDestroy();
    }
}
