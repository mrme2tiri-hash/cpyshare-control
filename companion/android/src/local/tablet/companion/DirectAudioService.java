package local.tablet.companion;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.media.session.PlaybackState;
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
    private PowerManager.WakeLock cpu;
    private android.net.wifi.WifiManager.WifiLock wifiLock;
    private boolean requestWifi;
    private int fixedOpus;

    private void updateWifiLock(boolean listening) {
        try {
            if (!listening && wifiLock != null) {
                if (wifiLock.isHeld()) wifiLock.release();
                wifiLock = null;
            } else if (listening && requestWifi && wifiLock == null) {
                android.net.wifi.WifiManager wifi = getApplicationContext()
                        .getSystemService(android.net.wifi.WifiManager.class);
                if (wifi == null) return;
                wifiLock = wifi.createWifiLock(android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                        "cpyshare:audio");
                wifiLock.acquire();
                AppLog.event(this, "Wi-Fi low-latency lock held=" + wifiLock.isHeld());
            }
        } catch (RuntimeException unavailable) {
            wifiLock = null;
            AppLog.event(this, "Wi-Fi lock unavailable · " + unavailable.getClass().getSimpleName());
        }
    }
    static volatile boolean receiving, reduceClicks, autoSync;
    static volatile int channels;
    static volatile boolean paused;
    static volatile QualityPcm.Mode mode = QualityPcm.Mode.QUALITY;
    static volatile String captureStats = "";
    private CapturePcm.Mode captureMode;
    private int sourceMode;

    static volatile int occupied, ready;
    static volatile String notice = "";
    private DirectPlayer player;
    private Mix secondary;
    private static final int SECOND_NOTICE = 3;
    private final java.util.concurrent.ScheduledExecutorService metadata =
            new java.util.concurrent.ScheduledThreadPoolExecutor(1, new java.util.concurrent.ThreadPoolExecutor.DiscardPolicy());
    private final Peer[] slots = new Peer[2]; // Owned by the main thread.
    private volatile Peer[] outputs = new Peer[0];
    private boolean capturing, sourcePaused, pausedForInterruption;
    private AudioControl focus;
    private volatile int captureRevision;
    private final java.util.concurrent.ExecutorService controls =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    static volatile int reconnectable, adbSources, opusSources;

    static QualityPcm.Mode savedMode(android.content.SharedPreferences prefs) {
        if (prefs.getBoolean("stability", false)) return QualityPcm.Mode.ADAPTIVE;
        if (prefs.getBoolean("cinema", false)) return QualityPcm.Mode.CINEMA;
        return prefs.getBoolean("quality", true) ? QualityPcm.Mode.QUALITY : QualityPcm.Mode.LOW;
    }

    boolean option(String key, boolean fallback) {
        return getSharedPreferences("direct", MODE_PRIVATE).getBoolean(key, fallback);
    }

    void interruptPlayback() {
        if (stopped || player == null || paused) return;
        pausedForInterruption = true;
        setPaused(true);
        if (option("interrupt", true)) {
            for (Peer peer : slots) if (peer != null && peer.connected) {
                peer.interrupted = true;
                controls.execute(() -> peer.send('P'));
            }
        }
    }

    private void sourceCommand(Peer peer, int key) {
        if (stopped || peer.closed) return;
        int manual = AudioControl.mediaKey(key);
        if (manual != 0) {
            if (option("remoteMedia", false)) {
                if (key == 'p' || key == 's') sourcePaused = false;
                AudioControl.dispatch(this, manual);
            }
            return;
        }
        if (!option("mediaKeys", true)) return;
        peer.remotePaused = key != 'G';
        if (key == 'G') {
            if (sourcePaused) AudioControl.dispatch(this, true);
            sourcePaused = false;
        } else {
            for (Peer other : outputs) if (other != peer && !other.remotePaused) return;
            if (!sourcePaused) AudioControl.dispatch(this, false);
            sourcePaused = key == 'P';
        }
    }

    private void readCommands(Peer peer, SSLSocket socket) throws IOException {
        InputStream input = socket.getInputStream();
        if (!AudioControl.supported(socket)) { input.read(); return; }
        long next = 0;
        while (!stopped && !peer.closed) {
            int key = input.read();
            if (key != 'P' && key != 'G' && key != 'S'
                    && !(AudioControl.remote(socket) && AudioControl.mediaKey(key) != 0)) return;
            long now = SystemClock.elapsedRealtime();
            if (now < next) continue;
            next = now + 100;
            main.post(() -> sourceCommand(peer, key));
        }
    }

    private void temporaryNotice(String message) {
        notice = message;
        main.postDelayed(() -> { if (!stopped && message.equals(notice)) notice = ""; }, 2500);
    }

    private void restart(int index, boolean reconnect, boolean catchUp) {
        if (!receiving) {
            for (Peer peer : outputs) { peer.queue.reset(); peer.slowWrites = 0; }
            lastSignal = 0;
            captureStats = "";
            captureRevision++;
            temporaryNotice("Restarting capture…");
            return;
        }
        if (index < 0 || index >= slots.length) return;
        Peer peer = slots[index];
        if (peer == null || !peer.connected) return;
        if (reconnect && peer.retry != null) {
            peer.retry.removeExtra("tcpFallback");
            replace(peer, 0);
            return;
        }
        if (catchUp) {
            peer.startupUntil = 0;
            peer.queue.clear();
        }
        peer.mix.buffering();
        peer.revision++;
        refreshPeers();
        temporaryNotice("Playback refreshed.");
    }

    private void replace(Peer peer, int attempts) {
        logPeer(peer, "Reconnect scheduled · retry=" + attempts);
        peer.close();
        peer.connected = false;
        peer.mix.buffering();
        refreshPeers();
        if (ready == 0) {
            status = "Reconnecting…";
            announce();
        }
        notice = "Reconnecting source " + (peer.index + 1) + "…";
        main.postDelayed(() -> {
            if (!stopped && slots[peer.index] == peer)
                startPeer(peer.retry, false, peer.index, attempts);
        }, attempts == 0 ? 400 : attempts * 1400);
    }

    private volatile long publishedEpoch;

    // UI and service callbacks share the main thread. The renderer only reads gain.
    static final class Mix {
        volatile int level = 100;
        volatile boolean microphone, micPending, hasTicket;
        String micHost;
        volatile int mediaLevel = 65, micLevel = 85;
        Runnable remember = () -> {};
        volatile boolean muted;
        volatile String name = "";
        String health = "Buffering…", counters = "";
        void buffering() {
            health = "Buffering…";
            counters = "";
        }
        boolean direct, bridge;
        volatile boolean remote;
        volatile NowPlaying info;
        volatile boolean details;
        boolean sourcePaused;
        boolean controllable() { return direct || remote; }
        final int id = android.view.View.generateViewId();
        int slot, route;

        float gain(boolean dual) {
            return muted ? 0f : level / (dual ? 200f : 100f);
        }
    }
    static final Mix[] mixes = new Mix[2];

    static final class Peer {
        Mix mix;
        volatile MicLink voice;
        final int index;
        final PcmQueue queue;
        final LocalAdb.Traffic traffic = new LocalAdb.Traffic();
        volatile long revision, received, lastRead, lastAudible, gapAt;
        volatile int gap;
        volatile boolean stopping;
        final java.util.concurrent.CountDownLatch sent = new java.util.concurrent.CountDownLatch(1);
        boolean remotePaused, interrupted, opus, refreshTiming;
        int opusBitrate, fixedRate;
        volatile OpusInput timing;
        int desiredRate(boolean dual) {
            if (fixedRate != 0) return Math.min(fixedRate, LocalAdb.opusBitrate(dual));
            if (mode != QualityPcm.Mode.ADAPTIVE) return LocalAdb.opusBitrate(dual);
            return AdaptiveOpus.limit(retry == null ? 0 : retry.getIntExtra("opusLimit", 0), LocalAdb.opusBitrate(dual));
        }
        AdbMedia readerInfo;
        String captureAddress;
        final java.util.concurrent.atomic.AtomicBoolean decoding = new java.util.concurrent.atomic.AtomicBoolean();
        final NowPlaying.Timeline timeline = new NowPlaying.Timeline();
        final AudioRecovery recovery = new AudioRecovery();
        volatile long startupUntil, lastLongGap;
        boolean stallReported;
        volatile String opusError;
        volatile boolean codecFailure;
        volatile com.tananaev.adblib.AdbConnection adb;
        volatile Intent retry;
        int attempts;

        void send(int command) {
            try {
                Socket socket = connection;
                if (adb != null) LocalAdb.media(adb, command);
                else if (socket instanceof SSLSocket && AudioControl.supported((SSLSocket)socket))
                    socket.getOutputStream().write(command);
            } catch (Exception unavailable) { }
        }

        final AudioTiming arrivals = new AudioTiming();
        long sessionStart, sessionRefills, sessionUnderruns;
        volatile long slowWrites;
        volatile AudioServer server;
        volatile TcpAudio relay;
        volatile Socket connection;
        volatile Thread reader;
        volatile boolean closed;
        volatile boolean connected;
        Peer(int index, boolean receiving, boolean large) {
            this.index = index;
            queue = receiving ? new PcmQueue(QualityPcm.CAPACITY, LivePcm.BLOCK_BYTES)
                    : large ? new PcmQueue(96, PcmQueue.BYTES) : new PcmQueue();
        }

        void close() {
            closed = true;
            if (readerInfo != null) readerInfo.closeReader();
            queue.close();
            // The decoder may be polling MediaCodec instead of reading the socket.
            Thread activeReader = reader;
            if (adb != null && activeReader != null) activeReader.interrupt();
            new Thread(() -> {
                if (voice != null) voice.close();
                TcpAudio tcp = relay;
                if (tcp != null) tcp.cancel();
                AudioServer endpoint = server;
                if (endpoint != null) endpoint.close();
                Socket socket = connection;
                if (socket != null) try { socket.close(); } catch (IOException ignored) { }
            }, "direct-close").start();
        }
    }
    private volatile boolean stopped;
    private String stopReason;
    private void endSession(String reason) {
        stopReason = reason;
        ListeningRecovery.clear(this);
        AppLog.event(this, "Stop requested · " + reason + " · ready mask=" + ready);
        stopSelf();
    }

    private void logPeer(Peer peer, String event) {
        AppLog.event(this, "Source " + (peer.index + 1) + " · " + event
                + " · " + (peer.opus ? "Opus " + peer.opusBitrate : peer.mix != null && peer.mix.direct ? "PCM" : "stream")
                + " · " + (peer.traffic.tcp ? "TCP" : peer.mix != null && peer.mix.direct ? "ADB" : peer.mix != null && peer.mix.bridge ? "bridge" : "Android capture")
                + " · attempt=" + peer.attempts);
    }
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
            .setContentTitle(sourceMode == SenderMix.MEDIA ? "cpyshare · Direct audio" : "cpyshare · Microphone sharing").setContentText(text)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(new Notification.Action.Builder(null, "Stop", stop).build()).build();
    }

    void startPlayer() {
        paused = false;
        player = new DirectPlayer(this);
    }

    void stopServer() {
        endSession("Stopped by system media controls.");
    }

    void pauseServer(boolean value) {
        // Explicit server actions never resume or pause the source.
        for (Peer peer : slots) if (peer != null) peer.interrupted = false;
        setPaused(value);
    }

    void setPaused(boolean value) {
        if (stopped || player == null || paused == value) return;
        paused = value;
        updateWifiLock(receiving && !value);
        checkpoint();
        AppLog.event(this, value ? "Audio paused" : "Audio resumed");
        if (value) {
            publishedEpoch++;
            for (Peer peer : slots) if (peer != null) {
                peer.startupUntil = 0;
                peer.queue.clear();
            }
        }
        if (!value) {
            for (Peer peer : slots) if (peer != null)
                peer.recovery.resume(SystemClock.elapsedRealtime());
            pausedForInterruption = false;
            if (focus != null) focus.request();
            for (Peer peer : slots) if (peer != null && peer.interrupted) {
                peer.interrupted = false;
                controls.execute(() -> peer.send('G'));
            }
        }
        announce();
    }

    private Mix controllable(int slot) {
        Peer peer = slots[slot];
        return peer != null && peer.connected && !peer.closed && peer.mix.controllable() ? peer.mix : null;
    }

    private void closeSecond() {
        if (secondary == null) return;
        secondary = null;
        getSystemService(NotificationManager.class).cancel(SECOND_NOTICE);
    }

    void selectSource(Mix mix) {
        if (mix != null && mix == secondary && controllable(mix.slot) == mix) {
            announce(mix);
            sourceKey(mix, '?');
        }
    }

    private void announce() {
        announce(player == null ? null : player.source());
    }

    // Some system players resolve both MediaStyle cards to the same session
    // by package. Keep just one session, and use direct notification actions
    // for the other source. Tapping that notification promotes it.
    private void announce(Mix preferred) {
        if (stopped) return;
        NotificationManager notices = getSystemService(NotificationManager.class);
        if (player != null) {
            Mix first = controllable(0), second = controllable(1);
            if (first == null || (second != null && preferred == second)) {
                Mix swap = first;
                first = second;
                second = swap;
            }
            Mix current = player.source();
            // A bitrate change temporarily closes the transport but keeps the mixer slot.
            boolean retained = current != null && slots[current.slot] != null && slots[current.slot].mix == current;
            if (current != null && current != first && current != second && !retained) {
                AppLog.event(this, "Retiring disconnected media session");
                // Keep the system card in place on swaps. Retire a disconnected session.
                player.release();
                player = new DirectPlayer(this);
            }
            if (second == null) closeSecond();
            else secondary = second;
            player.publish(first, paused, second);
            if (second != null) notices.notify(SECOND_NOTICE, player.otherNotification(second));
        }
        notices.notify(2, notification(status));
    }

    private void updatePlayer(Mix mix) {
        if (player == null) return;
        NotificationManager notices = getSystemService(NotificationManager.class);
        if (mix == secondary) {
            notices.notify(SECOND_NOTICE, player.otherNotification(mix));
        } else if (mix == player.source()) {
            player.publish(mix, paused, secondary);
            notices.notify(2, notification(status));
        } else announce();
    }

    void sourceKey(Mix mix, int key) {
        if (mix == null || stopped || !receiving || !mix.controllable()) return;
        for (Peer peer : slots) {
            if (peer == null || peer.mix != mix || !peer.connected || peer.closed) continue;
            if (key == '?') {
                if (peer.readerInfo != null) peer.readerInfo.refresh();
                else if (mix.details) controls.execute(() -> { if (!peer.closed) peer.send('?'); });
                return;
            }
            if (AudioControl.mediaKey(key) == 0) return;
            if (key == 'r' || key == 'f' || key == 'b' || key == 'n') {
                peer.refreshTiming = true;
                logPeer(peer, "Media navigation · awaiting updated position");
            }
            if (key == 'p' || key == 's') {
                mix.sourcePaused = key == 's';
                peer.interrupted = false;
            }
            controls.execute(() -> {
                if (peer.closed) return;
                if (peer.readerInfo != null && peer.readerInfo.control(key)) return;
                peer.send(key);
                if (peer.readerInfo != null) peer.readerInfo.refresh();
                else if (mix.details) peer.send('?');
            });
            updatePlayer(mix);
            return;
        }
    }

    private void updateInfo(Peer peer, NowPlaying sample) {
        main.post(() -> {
            if (stopped || peer.closed || slots[peer.index] != peer) return;
            Mix mix = peer.mix;
            int before = peer.timeline.reported();
            NowPlaying info = peer.timeline.merge(sample);
            if (before != peer.timeline.reported()) {
                logPeer(peer, "Media input · " + sample.timing() + " · effective " + info.timing());
            }
            boolean held = info.state == 0 ? mix.sourcePaused : info.state == PlaybackState.STATE_PAUSED
                    || info.state == PlaybackState.STATE_STOPPED;
            boolean changed = held != mix.sourcePaused || !info.samePlayback(mix.info);
            mix.info = info;
            boolean requested = peer.refreshTiming && sample.position >= 0;
            if (requested) {
                peer.refreshTiming = false;
                logPeer(peer, "Media navigation reply · " + sample.timing());
            }
            if (!changed && !requested) return;
            mix.sourcePaused = held;
            updatePlayer(mix);
        });
    }

    static int freeSlot(int mask) {
        return mask == 3 ? -1 : (mask & 1) == 0 ? 0 : 1;
    }

    private long nextHealth;

    private void logPlayback() {
        long now = SystemClock.elapsedRealtime();
        if (now < nextHealth || stopped || player == null) return;
        nextHealth = now + 15000;
        try {
            for (Peer peer : slots) {
                if (peer == null || !peer.connected || peer.mix.info == null) continue;
                logPeer(peer, "Media · " + peer.mix.info.timing());
            }
            player.refreshTiming(paused);
            AppLog.event(this, "Playback · foreground type=" + getForegroundServiceType()
                    + " · ready mask=" + ready + " · second card=" + (secondary != null)
                    + " · " + player.diagnostics() + " · " + ListeningRecovery.battery(this));
        } catch (RuntimeException unavailable) {
            AppLog.event(this, "Playback status unavailable");
        }
    }

    private void refreshPeers() {
        int mask = 0, live = 0, reusable = 0, adb = 0, opus = 0;
        java.util.ArrayList<Peer> targets = new java.util.ArrayList<>(2);
        for (Peer peer : slots) {
            if (peer == null) continue;
            mask |= 1 << peer.index;
            if (peer.connected) {
                if (peer.retry != null) reusable |= 1 << peer.index;
                live |= 1 << peer.index;
                if (peer.adb != null) {
                    adb |= 1 << peer.index;
                    if (peer.opus) opus |= 1 << peer.index;
                }
                targets.add(peer);
            }
        }
        adbSources = adb;
        opusSources = opus;
        reconnectable = reusable;
        occupied = mask;
        int previousLive = ready;
        ready = live;
        if (previousLive != live) {
            checkpoint();
            nextHealth = 0;
            AppLog.event(this, "Mixer ready mask=" + live + " · occupied mask=" + mask);
        }
        if (!receiving && outputs.length != targets.size()) outputs = targets.toArray(new Peer[0]);
        if (live != 0) {
            String count = live == 3 ? "2" : "1";
            String next = receiving ? "Receiving · " + count + (live == 3 ? " sources" : " source")
                    + " · " + mode.label
                    : "Sending · " + count + (live == 3 ? " listeners" : " listener");
            if (live != mask) next += " · Connecting…";
            if (!status.equals(next) || previousLive != live) {
                status = next;
                announce();
            }
        } else if (previousLive != 0 && player != null) {
            announce();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        Intent[] restore = null;
        if (intent == null || ListeningRecovery.RESTORE.equals(intent.getAction())) {
            if (active) return restartPolicy();
            restore = ListeningRecovery.take(this);
            AppLog.event(this, "Service recovery · sticky=" + (intent == null) + " · sources=" + restore.length);
            if (restore.length == 0) {
                endSession("Automatic recovery unavailable. Reconnect from Listen.");
                return START_NOT_STICKY;
            }
            intent = restore[0];
        }
        return handle(intent, restore);
    }

    private void checkpoint() {
        if (active && receiving && !stopped && stopReason == null) ListeningRecovery.save(this, slots);
    }

    private int restartPolicy() {
        return active && receiving && stopReason == null && option("recover", false)
                ? START_STICKY : START_NOT_STICKY;
    }

    private int handle(Intent intent, Intent[] restore) {
        String action = intent.getAction();
        if (action == null || "stop".equals(action)) {
            endSession(action == null ? "Audio service restarted without a session."
                    : intent.getBooleanExtra("screenStop", false) ? "Stopped from the app." : "Stopped from the notification.");
            return START_NOT_STICKY;
        }
        if (action.startsWith("server.")) {
            if (player == null) { if (!active) stopSelf(); }
            else if ("server.stop".equals(action)) stopServer();
            else if ("server.play".equals(action) || "server.pause".equals(action))
                pauseServer("server.pause".equals(action));
            return restartPolicy();
        }
        if ("media".equals(action) || action.startsWith("source.")) {
            int index = intent.getIntExtra("slot", -1);
            Peer peer = index >= 0 && index < slots.length ? slots[index] : null;
            if (!active) stopSelf();
            else if (peer != null && peer.mix.id == intent.getIntExtra("source", -1)) {
                if ("source.openMic".equals(action)) {
                    if (receiving && peer.connected && peer.mix.direct && peer.adb != null && peer.voice == null) {
                        new Thread(() -> {
                            if (peer.closed) return;
                            try (com.tananaev.adblib.AdbStream launch = peer.adb.open(
                                    "exec:am start -n local.tablet.companion/.MicShareActivity >/dev/null 2>&1 && echo OK")) {
                                if (LocalAdb.reader(launch, null).read() == 'O') logPeer(peer, "Microphone prompt requested");
                            } catch (Exception unavailable) {
                                if (!peer.closed) logPeer(peer, "Microphone prompt unavailable · open manually");
                            }
                        }, "open-microphone").start();
                    }
                } else if ("source.mic".equals(action)) {
                    if (receiving && peer.connected && peer.mix.direct && peer.adb != null) {
                        String ticket = intent.getStringExtra("micInvite");
                        if (ticket == null) detachMic(peer);
                        else attachMic(peer, ticket);
                    }
                } else if ("source.select".equals(action)) {
                    selectSource(peer.mix);
                } else sourceKey(peer.mix, intent.getIntExtra("key", 0));
            }
            return restartPolicy();
        }
        if ("route".equals(action)) {
            int index = intent.getIntExtra("slot", -1);
            int route = intent.getIntExtra("route", -1);
            Peer peer = index >= 0 && index < slots.length ? slots[index] : null;
            if (!active) stopSelf();
            else if (receiving && peer != null && peer.connected && peer.retry != null
                    && route >= 0 && route <= 3 && peer.mix.route != route
                    && (peer.mix.bridge || (peer.mix.direct && (route & 1) == 0))) {
                peer.retry = new Intent(peer.retry).putExtra("pcSpeakers", (route & 1) != 0)
                        .putExtra("tvSpeakers", (route & 2) != 0);
                replace(peer, 0);
            }
            return restartPolicy();
        }
        if ("pcm".equals(action) || "opus".equals(action)) {
            int index = intent.getIntExtra("slot", -1);
            if (!active) stopSelf();
            else if (receiving && index >= 0 && index < slots.length) {
                Peer peer = slots[index];
                boolean opus = "opus".equals(action);
                if (peer != null && peer.retry != null && peer.connected && peer.adb != null && peer.opus != opus) {
                    peer.retry = new Intent(peer.retry).putExtra("adbOpus", opus);
                    replace(peer, 0);
                }
            }
            return restartPolicy();
        }
        if ("catchUp".equals(action) || "restart".equals(action) || "reconnect".equals(action)) {
            if (!active) stopSelf();
            else restart(intent.getIntExtra("slot", -1), "reconnect".equals(action), "catchUp".equals(action));
            return restartPolicy();
        }
        if ("play".equals(action) || "pause".equals(action)) {
            if (player != null) setPaused("pause".equals(action));
            else if (!active) stopSelf();
            return restartPolicy();
        }
        if ("remove".equals(action) || "add".equals(action)) {
            if (!active) stopSelf();
            else if ("remove".equals(action)) {
                int index = intent.getIntExtra("slot", -1);
                if (index >= 0 && index < slots.length && slots[index] != null)
                    finishPeer(slots[index], "");
            } else if (ready != 0 && occupied != 3) {
                String address = intent.getStringExtra("tvAddress");
                boolean savedBridge = intent.getBooleanExtra("savedBridge", false);
                boolean source = address != null || savedBridge || intent.hasExtra("invite") || intent.getStringExtra("micInvite") != null;
                if (receiving == source) {
                    for (Peer peer : slots) {
                        if (peer == null || peer.retry == null) continue;
                        if ((address != null && address.equals(peer.retry.getStringExtra("tvAddress")))
                                || (savedBridge && peer.retry.getBooleanExtra("savedBridge", false))) {
                            temporaryNotice("Already listening to this source. Choose another device.");
                            return restartPolicy();
                        }
                    }
                    startPeer(intent, true);
                }
            }
            return restartPolicy();
        }
        if (active) return restartPolicy();
        if (!"send".equals(action) && !"receive".equals(action)) {
            stopSelf();
            return restartPolicy();
        }
        if (restore == null) ListeningRecovery.clear(this);
        stopReason = null;
        AppLog.event(this, "Audio service start · " + ListeningRecovery.battery(this));
        notice = "";
        paused = false;
        lastSignal = 0;
        android.content.SharedPreferences prefs = getSharedPreferences("direct", MODE_PRIVATE);
        captureStats = "";
        captureMode = CapturePcm.Mode.from(prefs.getString("captureMode", ""));
        mode = savedMode(prefs);
        autoSync = prefs.getBoolean("autoSync", true);
        reduceClicks = prefs.getBoolean("clicks", false);
        channels = prefs.getInt("channels", ListeningPcm.STEREO);
        AppLog.event(this, "Session start · " + ("send".equals(action) ? "share" : "listen")
                + " · mode=" + mode.label + " · autoSync=" + autoSync + " · recovery=" + option("recover", false)
                + " · keepAwake=" + option("awake", true));
        active = true;
        boolean send = "send".equals(intent.getAction());
        receiving = !send;
        sourceMode = send ? intent.getIntExtra("source", SenderMix.MEDIA) : SenderMix.MEDIA;
        SenderMix.mode = sourceMode;
        if (sourceMode == SenderMix.MIC) captureMode = CapturePcm.Mode.MONO;
        status = send ? "Preparing a private invite…" : "Connecting…";
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Direct audio", NotificationManager.IMPORTANCE_LOW));
            if (!send) startPlayer();
            int type = send ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
            if (sourceMode == SenderMix.MIC) type = 0;
            if (sourceMode != SenderMix.MEDIA && Build.VERSION.SDK_INT >= 30)
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            startForeground(2, notification(status), type);
            if (!send) focus = new AudioControl(this);
            if (send && sourceMode != SenderMix.MIC) {
                Intent grant = intent.getParcelableExtra("grant");
                projection = getSystemService(MediaProjectionManager.class)
                        .getMediaProjection(Activity.RESULT_OK, grant);
                projection.registerCallback(new MediaProjection.Callback() {
                    @Override public void onStop() { if (!stopped) { status = "Android ended capture. Start sharing again to approve."; endSession(status); } }
                }, main);
            }
        } catch (RuntimeException error) {
            status = "Android denied capture or playback. Try again from the app.";
            endSession(status);
            return START_NOT_STICKY;
        }
        if (getSharedPreferences("direct", MODE_PRIVATE).getBoolean("awake", true)) {
            try {
                cpu = getSystemService(PowerManager.class).newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK, "cpyshare:direct-audio");
                cpu.acquire(4 * 60 * 60 * 1000L);
            } catch (RuntimeException unavailable) { cpu = null; }
        }
        fixedOpus = AdaptiveOpus.fixed(prefs.getInt("opusChoice", 0));
        requestWifi = prefs.getBoolean("wifiLatency", false);
        if (receiving) AppLog.event(this, "Listen · fixed Opus=" + fixedOpus + " · Wi-Fi lock requested=" + requestWifi);
        updateWifiLock(receiving && !paused);
        if (restore == null) startPeer(intent, false);
        else {
            for (int n = 0; n < restore.length; n++) startPeer(restore[n], n > 0, n, 1);
            notice = "Restoring playback…";
        }
        return restartPolicy();
    }

    private static void audioPriority() {
        try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO); }
        catch (SecurityException ignored) {}
    }

    private void detachMic(Peer peer) {
        MicLink link = peer.voice;
        peer.mix.microphone = peer.mix.micPending = false;
        peer.voice = null;
        if (link != null) new Thread(link::close, "mic-detach").start();
        logPeer(peer, "Microphone removed · media retained");
        announce();
    }

    private boolean currentMic(Peer peer, MicLink link) {
        return !stopped && !peer.closed && slots[peer.index] == peer && peer.voice == link;
    }

    private void attachMic(Peer peer, String ticket) {
        if (!currentMic(peer, null) || !peer.mix.direct || peer.mix.micHost == null) return;
        try {
            AudioInvite invite = new AudioInvite(ticket);
            if (invite.minutes != 0 || invite.bridge || !invite.address.equals(LocalAdb.address(peer.mix.micHost)))
                throw new IOException();
            MicLink link = new MicLink(invite);
            peer.voice = link;
            peer.mix.micPending = true;
            new Thread(() -> {
                try {
                    DataInputStream stream = link.connect(this, invite, true);
                    main.post(() -> {
                        if (!currentMic(peer, link)) return;
                        peer.mix.micPending = false;
                        peer.mix.microphone = true;
                        logPeer(peer, "Microphone attached · " + (link.raw ? "PCM" : "Opus"));
                        link.start(stream, reason -> main.post(() -> micFailed(peer, link, reason)));
                        announce();
                    });
                } catch (Exception e) {
                    link.close();
                    main.post(() -> micFailed(peer, link, "setup · " + ShareNetwork.reason(e)));
                }
            }, "mic-attach").start();
        } catch (Exception invalid) {
            temporaryNotice("Use a fresh microphone invite from this device.");
        }
    }

    private void micFailed(Peer peer, MicLink link, String reason) {
        if (!currentMic(peer, link)) return;
        logPeer(peer, "Microphone ended · " + reason);
        peer.voice = null;
        peer.mix.microphone = peer.mix.micPending = false;
        temporaryNotice("Microphone disconnected. Media continues. Add a fresh invite to retry.");
        announce();
    }

    private void startPeer(Intent intent, boolean additional) {
        startPeer(intent, additional, freeSlot(occupied), 0);
    }

    private void startPeer(Intent intent, boolean additional, int index, int attempts) {
        if (index < 0 || stopped) return;
        Peer peer = new Peer(index, receiving, captureMode == CapturePcm.Mode.CINEMA);
        peer.fixedRate = fixedOpus;
        peer.attempts = attempts;
        if (intent.hasExtra("tvAddress") || intent.getBooleanExtra("savedBridge", false)) peer.retry = intent;
        peer.mix = slots[index] == null ? new Mix() : slots[index].mix;
        if (slots[index] == null) {
            peer.mix.level = intent.getIntExtra("restoreLevel", 100);
            peer.mix.muted = intent.getBooleanExtra("restoreMute", false);
        }
        mixes[index] = peer.mix;
        peer.mix.remember = this::checkpoint;
        peer.mix.direct = intent.hasExtra("tvAddress");
        peer.mix.slot = index;
        peer.mix.info = null;
        peer.mix.remote = peer.mix.details = false;
        peer.mix.bridge = intent.getBooleanExtra("savedBridge", false);
        peer.mix.route = (intent.getBooleanExtra("pcSpeakers", false) ? 1 : 0)
                | (intent.getBooleanExtra("tvSpeakers", false) ? 2 : 0);
        slots[index] = peer;
        notice = "";
        refreshPeers();
        boolean send = !receiving;
        boolean reconnect = !additional && intent.getBooleanExtra("saved", false);
        boolean bridge = intent.getBooleanExtra("savedBridge", false);
        String tv = intent.getStringExtra("tvAddress");
        String micInvite = intent.getStringExtra("micInvite");
        peer.mix.micHost = tv;
        peer.mix.microphone = peer.mix.micPending = false;
        peer.mix.hasTicket = micInvite != null && tv == null;
        if (micInvite != null && tv != null) {
            peer.retry = new Intent(intent);
            peer.retry.removeExtra("micInvite");
        }
        if (tv != null) {
            String name = getSharedPreferences("direct", MODE_PRIVATE).getString(SharingDevices.key(tv) + "Name", "");
            peer.mix.name = name.isEmpty() ? tv : name + " · " + tv;
        }
        peer.opus = tv != null && intent.getBooleanExtra("adbOpus", false);
        boolean dual = slots[1 - index] != null || intent.getBooleanExtra("restoreDual", false);
        intent.removeExtra("restoreDual");
        peer.opusBitrate = peer.desiredRate(dual);
        logPeer(peer, "Starting");
        boolean duplicate = intent.getBooleanExtra("tvSpeakers", false);
        int minutes = additional ? 0 : intent.getIntExtra("minutes", 0);
        new Thread(() -> {
            audioPriority();
            String result = "Stream ended.";
            boolean[] authorized = {false};
            try {
                AudioInvite saved = reconnect ? AudioPair.load(this, send) : null;
                if (send) sendAudio(peer, minutes, saved);
                else if (micInvite != null && tv == null) {
                    AudioInvite mic = new AudioInvite(micInvite);
                    try (MicLink link = new MicLink(mic)) {
                        peer.voice = link;
                        if (peer.closed || stopped) return;
                        peer.mix.name = "Microphone";
                        peer.opus = true;
                        peer.opusBitrate = 64000;
                        peer.traffic.tcp = true;
                        playPcm(peer, link.connect(this, mic));
                    }
                } else if (tv != null) {
                    boolean fallback = intent.getBooleanExtra("tcpFallback", false) && TcpAudio.allowFallback(this);
                    if (fallback) peer.traffic.fallback = "stream interrupted";
                    try (Socket socket = new Socket();
                         TcpAudio relay = !fallback && option("audioTcp", true) ? new TcpAudio(index) : null) {
                        peer.relay = relay;
                        peer.connection = socket;
                        if (!stopped && !peer.closed)
                            LocalAdb.listen(this, tv, socket, intent.getIntExtra("adbPort", 5555),
                                    intent.getBooleanExtra("adbWireless", false), duplicate, peer.opus, peer.opusBitrate, peer.traffic, relay, (input, adb) -> {
                                authorized[0] = true;
                                peer.adb = adb;
                                if (micInvite != null) main.post(() -> attachMic(peer, micInvite));
                                playPcm(peer, input);
                            });
                    }
                } else {
                    AudioInvite code = bridge ? SavedBridge.load(this) : reconnect ? saved : new AudioInvite(intent.getStringExtra("invite"));
                    peer.mix.name = (code.bridge ? "PC bridge · " : "") + code.address.getHostAddress();
                    peer.mix.bridge = bridge || code.enroll;
                    if (code.minutes != minutes) throw new IOException("Unexpected pairing request");
                    receiveAudio(peer, code, reconnect, intent.getBooleanExtra("pcSpeakers", false), duplicate);
                }
            } catch (TcpAudio.Unavailable unable) {
                if (!peer.closed) logPeer(peer, "Failure · " + unable.getClass().getSimpleName());
                result = unable.getMessage();
            } catch (LocalAdb.UnsupportedSpeakers unsupported) {
                if (!peer.closed) logPeer(peer, "Failure · " + unsupported.getClass().getSimpleName());
                result = unsupported.getMessage();
            } catch (SocketTimeoutException timeout) {
                if (!peer.closed) logPeer(peer, "Failure · " + timeout.getClass().getSimpleName());
                result = send && !peer.connected ? "Invite expired. Try again." : "Connection timed out.";
            } catch (Exception error) {
                if (!peer.closed) logPeer(peer, "Failure · " + error.getClass().getSimpleName());
                result = peer.opusError != null ? peer.opusError : peer.connected ? "Device disconnected."
                        : tv != null && authorized[0] ? "Audio playback could not start. Check the listening device’s output and retry."
                        : tv != null ? AdbSetup.failureMessage(error, intent.getBooleanExtra("adbWireless", false))
                        : send && peer.server == null ? inviteFailure(error, reconnect)
                        : duplicate ? "Sharing device speakers require Android 13+, an updated bridge and an app that allows capture."
                        : bridge ? "Check that the PC is signed in, the sharing device is awake and both addresses are unchanged."
                        : reconnect ? "Saved connection failed. Check the network and expiry or pair again."
                        : minutes > 0 ? "Pairing failed. Check the network and device storage."
                        : send ? "Listener disconnected. Create a fresh invite."
                        : "Connection failed. Check the network and use a fresh invite.";
            } finally {
                final String message = result;
                main.post(() -> finishPeer(peer, message));
            }
        }, "direct-peer-" + index).start();
    }

    private boolean fallbackTcp(Peer peer) {
        if (!peer.traffic.tcp || peer.retry == null || peer.closed || peer.stopping || stopped
                || peer.codecFailure || !TcpAudio.allowFallback(this)) return false;
        peer.retry = new Intent(peer.retry).putExtra("tcpFallback", true);
        replace(peer, 0);
        notice = "Direct TCP audio interrupted. Reconnecting source " + (peer.index + 1) + " over ADB…";
        return true;
    }

    // scrcpy fixes the encoder rate at launch. Wait for a successful join
    // and keep the lower rate through temporary reconnects in either slot.
    private void adjustOpusRates() {
        if (stopped || !receiving) return;
        boolean dual = slots[0] != null && slots[1] != null;
        if (dual && (!slots[0].connected || !slots[1].connected)) return;
        for (Peer source : slots) {
            if (source != null && source.connected && source.opus && source.retry != null
                    && !source.closed && !source.stopping
                    && source.opusBitrate != source.desiredRate(dual)) {
                logPeer(source, "Change Opus rate to " + source.desiredRate(dual));
                replace(source, 0);
                return;
            }
        }
    }

    private void finishPeer(Peer peer, String message) {
        // A replaced worker can return while its slot waits for the retry timer.
        if (stopped || slots[peer.index] != peer || (peer.closed && !message.isEmpty())) return;
        // A handoff invalidates the old TCP callback address. Reopen TCP on
        // the new route before using any explicitly enabled ADB fallback.
        if (!message.isEmpty() && peer.traffic.tcp && peer.retry != null && peer.connected
                && !peer.stopping && !peer.codecFailure && peer.attempts == 0
                && option("recover", false) && ShareNetwork.lastChange > 0
                && android.os.SystemClock.elapsedRealtime() - ShareNetwork.lastChange < 15000) {
            peer.retry.removeExtra("tcpFallback");
            logPeer(peer, "Network changed · reopening Direct TCP");
            replace(peer, 1);
            return;
        }
        if (!message.isEmpty() && fallbackTcp(peer)) return;
        if (!message.isEmpty() && peer.opus && peer.codecFailure && peer.retry != null
                && option("pcmFallback", false)) {
            peer.retry = new Intent(peer.retry).putExtra("adbOpus", false);
            replace(peer, 0);
            notice = "Opus failed. Reconnecting source " + (peer.index + 1) + " with PCM…";
            return;
        }
        if (!message.isEmpty() && receiving && peer.retry != null && AudioRecovery.canRetry(peer.attempts)
                && (peer.connected || peer.attempts > 0) && option("recover", false)) {
            replace(peer, peer.attempts + 1);
            return;
        }
        if (!message.isEmpty() && peer.traffic.tcp && !peer.codecFailure && !TcpAudio.allowFallback(this))
            message = "Direct TCP audio interrupted. Retry or choose Via ADB in Extra → Audio transport.";
        if (!peer.connected) invitation = "";
        logPeer(peer, message.isEmpty() ? "Removed from mixer" : "Stream ended");
        slots[peer.index] = null;
        mixes[peer.index] = null;
        if (receiving && message.isEmpty() && peer.connected && option("pauseStop", true))
            pauseAndClose(peer);
        else peer.close();
        refreshPeers();
        adjustOpusRates();
        if (ready == 0 && (occupied == 0 || !receiving)) {
            status = message.isEmpty() ? "Last source removed." : message;
            endSession(message.isEmpty() ? "Last source removed." : "Last stream ended.");
        } else {
            notice = message;
        }
    }

    // Independent of the renderer so switching modes cannot hide a stuck reader.
    private void checkAdb(Peer peer) {
        if (stopped || peer.closed || peer.stopping || slots[peer.index] != peer
                || !peer.connected || peer.queue.isClosed()) return;
        long now = SystemClock.elapsedRealtime();
        boolean stalled = peer.recovery.stalled(now, peer.lastRead, paused);
        if (peer.recovery.recovered(now)) peer.attempts = 0;
        if (stalled) {
            if (!peer.stallReported) logPeer(peer, "No data for 8 seconds");
            if (option("stallRecovery", true) && fallbackTcp(peer)) return;
            if (peer.retry != null && AudioRecovery.canRetry(peer.attempts) && option("stallRecovery", true)) {
                replace(peer, peer.attempts + 1);
                notice = "No audio for 8 seconds. Reconnecting source " + (peer.index + 1)
                        + " (" + (peer.attempts + 1) + "/" + AudioRecovery.MAX_RETRIES + ")…";
                return;
            }
            if (!peer.stallReported) {
                peer.stallReported = true;
                temporaryNotice(peer.retry == null ? "Audio stalled. Reconnect with a fresh microphone invite."
                        : "Source " + (peer.index + 1) + " stalled. Hold Restart to reconnect.");
            }
        } else peer.stallReported = false;
        main.postDelayed(() -> checkAdb(peer), 1000);
    }

    private void connected(Peer peer) {
        main.post(() -> {
            if (stopped || peer.closed) return;
            peer.connected = true;
            logPeer(peer, "Connected");
            if (receiving) {
                long now = SystemClock.elapsedRealtime();
                if (!paused && option("startupSync", true)) peer.startupUntil = now + 30000;
                if (peer.adb != null) {
                    peer.readerInfo = new AdbMedia(this, peer.adb, value -> updateInfo(peer, value));
                    peer.readerInfo.start();
                    peer.recovery.resume(now);
                    main.postDelayed(() -> checkAdb(peer), 1000);
                } else if (peer.captureAddress != null) {
                    peer.readerInfo = option("captureAdbInfo", true) ? AdbMedia.paired(this, peer.captureAddress,
                            value -> updateInfo(peer, value)) : null;
                    peer.mix.details = peer.readerInfo != null;
                    if (peer.readerInfo != null) peer.readerInfo.start();
                    else peer.mix.info = NowPlaying.unavailable(option("captureAdbInfo", true)
                            ? "Media details need a saved Wireless debugging pairing."
                            : "ADB media details disabled in Extra.");
                }
            }
            if (receiving && paused && option("interrupt", true) && pausedForInterruption) {
                peer.interrupted = true;
                controls.execute(() -> peer.send('P'));
            }
            invitation = "";
            refreshPeers();
            adjustOpusRates();
            if (!receiving && !capturing) {
                capturing = true;
                new Thread(this::captureAudio, "direct-capture").start();
            }
        });
    }

    private static String inviteFailure(Exception error, boolean saved) {
        if (error instanceof java.net.NoRouteToHostException)
            return "No private route. Check Wi-Fi or connect both devices to the same VPN.";
        if (error instanceof java.net.SocketException)
            return "Couldn’t open the audio port. Check local network access and try again.";
        if (saved) return "Paired address or key unavailable. Rejoin the same network or pair again.";
        return "Couldn’t create a secure invite (" + error.getClass().getSimpleName() + "). Try again.";
    }

    static InetAddress localAddress(android.content.Context context) throws IOException {
        return localAddress(context, null);
    }

    private static InetAddress localAddress(android.content.Context context, InetAddress preferred) throws IOException {
        return new ShareNetwork(context).select(ShareNetwork.mode(context), preferred);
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
        try (AudioServer endpoint = new AudioServer(localAddress(this, saved == null ? null : saved.address), minutes, saved)) {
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
            endpoint.microphone = sourceMode == SenderMix.MIC && saved == null && minutes == 0;
            try (Socket client = endpoint.accept(option("remoteMedia", false))) {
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
                boolean micOpus = endpoint.microphone && MicLink.OPUS.equals(((SSLSocket)client).getApplicationProtocol());
                if (endpoint.microphone) logPeer(peer, "Microphone sender · " + (micOpus ? "Opus" : "PCM"));
                try (MicEncoder encoder = micOpus ? new MicEncoder(out) : null) {
                    if (!micOpus) out.write(new byte[]{'P','C','M','1'});
                    client.setSoTimeout(0);
                    // End promptly when the receiver disconnects, even during silence.
                    new Thread(() -> {
                        try {
                            readCommands(peer, (SSLSocket)client);
                            if (endpoint.microphone && !peer.closed) logPeer(peer, "Microphone listener closed");
                        } catch (IOException e) {
                            if (endpoint.microphone && !peer.closed)
                                logPeer(peer, "Microphone control ended · " + ShareNetwork.reason(e));
                        }
                        peer.queue.close();
                        try { client.close(); } catch (IOException ignored) { }
                    }, "direct-close").start();
                    connected(peer);
                    byte[] packet = new byte[PcmQueue.BYTES];
                    while (!stopped && !peer.closed) {
                        int n = peer.queue.take(packet);
                        if (n < 0) break;
                        long before = SystemClock.elapsedRealtime();
                        try {
                            if (encoder == null) out.write(packet, 0, n);
                            else encoder.write(packet, n);
                        } catch (IOException | RuntimeException e) {
                            if (endpoint.microphone && !peer.closed)
                                logPeer(peer, "Microphone send ended · " + ShareNetwork.reason(e));
                            throw e;
                        }
                        if (SystemClock.elapsedRealtime() - before > 25) peer.slowWrites++;
                    }
                }
            }
        }
    }

    private void captureAudio() {
        audioPriority();
        while (!stopped) {
            int revision = captureRevision;
            try {
                captureAndroid(revision);
            } catch (Exception failure) {
                if (stopped || revision != captureRevision) continue;
                main.post(() -> {
                    if (stopped) return;
                    status = captureMode == CapturePcm.Mode.STANDARD
                            ? "Capture ended. Check permission and start sharing again."
                            : captureMode.label + " capture failed. Try Standard and approve capture again.";
                    endSession(status);
                });
                return;
            }
        }
    }

    private void captureAndroid(int revision) throws Exception {
        AudioPlaybackCaptureConfiguration capture = sourceMode == SenderMix.MIC ? null :
                new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
        CapturePcm pcm = new CapturePcm(captureMode);
        int mask = captureMode.channels == 1 ? AudioFormat.CHANNEL_IN_MONO : AudioFormat.CHANNEL_IN_STEREO;
        AudioFormat format = new AudioFormat.Builder().setSampleRate(captureMode.rate)
                .setChannelMask(mask).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        int minimum = AudioRecord.getMinBufferSize(captureMode.rate, mask, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord.Builder builder = new AudioRecord.Builder();
        if (capture == null) builder.setAudioSource(MediaRecorder.AudioSource.MIC);
        else builder.setAudioPlaybackCaptureConfig(capture);
        AudioRecord record = builder
                .setAudioFormat(format).setBufferSizeInBytes(captureMode.bufferBytes(minimum)).build();
        AudioRecord microphone = null;
        byte[] voice = new byte[pcm.output.length / 2];
        try {
            if (sourceMode == SenderMix.BOTH) {
                microphone = new AudioRecord(MediaRecorder.AudioSource.MIC, 48000, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT, Math.max(8192,
                        AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)));
                microphone.startRecording();
                if (microphone.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                    throw new IOException("Microphone unavailable");
            }
            if (record.getChannelCount() != captureMode.channels || record.getSampleRate() != captureMode.rate)
                throw new IOException("Unexpected capture format");
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IOException("Capture denied.");
            AudioTiming timing = new AudioTiming();
            long nextStats = 0;
            while (!stopped && revision == captureRevision) {
                int n = record.read(pcm.input, 0, pcm.input.length, AudioRecord.READ_BLOCKING);
                long now = SystemClock.elapsedRealtime();
                timing.read(now);
                int bytes = pcm.convert(n);
                if (microphone != null && bytes > 0) {
                    int got = microphone.read(voice, 0, bytes / 2, AudioRecord.READ_NON_BLOCKING);
                    if (got < 0) throw new IOException("Microphone stopped");
                    SenderMix.apply(pcm.output, bytes, voice, got, SenderMix.media, SenderMix.mic);
                } else if (sourceMode == SenderMix.MIC) {
                    SenderMix.apply(pcm.output, bytes, voice, 0, SenderMix.mic, 0);
                }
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
        } finally {
            if (microphone != null) microphone.release();
            record.release();
        }
    }

    private void readNetwork(Peer peer, DataInputStream input) {
        audioPriority();
        byte[] data = new byte[LivePcm.BLOCK_BYTES];
        try (OpusInput decoder = peer.opus ? new OpusInput(input) : null) {
            peer.timing = decoder;
            if (decoder != null) input = new DataInputStream(decoder);
            long previousRead = 0;
            while (!stopped && !peer.closed) {
                input.readFully(data);
                long now = SystemClock.elapsedRealtime();
                if (previousRead != 0 && now - previousRead > 25) {
                    peer.gap = (int)Math.min(now - previousRead, 1000);
                    peer.gapAt = now;
                    if (peer.gap >= 150) peer.lastLongGap = now;
                }
                peer.received += data.length / LivePcm.FRAME_BYTES;
                peer.lastRead = now;
                MicLink voice = peer.voice;
                if (voice != null && peer.mix.microphone) voice.mix(data, peer.mix.mediaLevel, peer.mix.micLevel);
                boolean audible = hasSignal(data, data.length);
                if (audible) peer.lastAudible = now;
                previousRead = now;
                peer.arrivals.read(now);
                // Serialize with the pause-time clear so an in-flight block
                // cannot slip back into the queue after it was emptied.
                synchronized (peer.queue) {
                    if (!paused) peer.queue.offer(data, data.length, !audible);
                }
            }
        } catch (IOException | RuntimeException ended) {
            if (peer.opus && !peer.closed && !stopped) {
                if (ended instanceof OpusInput.CodecFailure) {
                    peer.codecFailure = true;
                    peer.opusError = ended.getMessage();
                } else if (ended instanceof RuntimeException) {
                    peer.codecFailure = true;
                    peer.opusError = "Opus decoder failed on listening device. Try PCM.";
                } else if (ended instanceof EOFException) {
                    peer.opusError = "Opus stream ended unexpectedly. Reconnect to the sharing device.";
                } else {
                    peer.opusError = "Audio via ADB interrupted. Check the connection to the sharing device.";
                }
            }
            // Closing the queue wakes playback, including while paused or priming.
        } finally { peer.queue.close(); }
    }

    private void receiveAudio(Peer peer, AudioInvite invite, boolean reconnect, boolean speakers, boolean duplicate) throws Exception {
        try (SSLSocket client = (SSLSocket)Link.socket(invite.pin)) {
            peer.connection = client;
            if (stopped || peer.closed) return;
            ShareNetwork.connect(this, client, invite.address, invite.port, 6000);
            client.setSoTimeout(6000);
            client.setTcpNoDelay(true);
            AudioControl.offer(client, true, invite.bridge);
            client.startHandshake();
            if (invite.bridge) client.setSoTimeout(25000);
            if (reconnect && AudioPair.expiry(this, false) == 0) throw new IOException("Expired");
            client.getOutputStream().write(invite.request());
            if (invite.bridge) client.getOutputStream().write((duplicate ? 4 : 0) | (speakers ? 1 : 0));
            DataInputStream input = new DataInputStream(client.getInputStream());
            int response = input.readInt();
            if (response == 0x54563133) throw new LocalAdb.UnsupportedSpeakers();
            if (invite.enroll) {
                if (response != 0x50414952) throw new IOException("Missing bridge pairing");
                byte[] token = new byte[16];
                input.readFully(token);
                SavedBridge.save(this, invite, token);
                peer.retry = new Intent().putExtra("savedBridge", true).putExtra("pcSpeakers", speakers)
                        .putExtra("tvSpeakers", duplicate);
                client.getOutputStream().write(1);
                response = input.readInt();
            }
            if (invite.minutes > 0) {
                if (response != 0x50414952) throw new IOException("Missing pairing response");
                byte[] token = new byte[16];
                input.readFully(token);
                AudioPair.save(this, false, invite, AudioServer.hex(token));
                client.getOutputStream().write(1);
                response = input.readInt();
            }
            if (response != 0x50434d31) throw new IOException("Invalid format");
            if (invite.bridge) client.setSoTimeout(6000);
            peer.mix.remote = AudioControl.remote(client);
            if (!invite.bridge && peer.mix.remote) peer.captureAddress = invite.address.getHostAddress();
            peer.mix.details = AudioControl.metadata(client);
            if (peer.mix.details) {
                input = new DataInputStream(new MediaFrames(input, bytes -> {
                    if (stopped || peer.closed || !peer.decoding.compareAndSet(false, true)) return;
                    metadata.execute(() -> {
                        try { updateInfo(peer, MediaFrames.decode(bytes, peer.mix.info)); }
                        finally { peer.decoding.set(false); }
                    });
                }));
            }
            playPcm(peer, input);
        }
    }

    private static final class TrackOutput implements QualityPcm.Output {
        final AudioTrack track;
        long writtenFrames;

        TrackOutput(QualityPcm.Mode mode) throws IOException {
            track = SpeakerService.openTrack(48 * 120);
            track.setBufferSizeInFrames(mode.outputMs * 48);
        }

        public int write(byte[] pcm, int offset, int bytes) {
            int n = track.write(pcm, offset, bytes, AudioTrack.WRITE_NON_BLOCKING);
            if (n > 0) writtenFrames += n / LivePcm.FRAME_BYTES;
            return n;
        }
        public void start() { track.play(); }
        public int underruns() { return track.getUnderrunCount(); }
        public boolean speed(float multiplier) {
            try {
                track.setPlaybackParams(new PlaybackParams().allowDefaults()
                        .setAudioFallbackMode(PlaybackParams.AUDIO_FALLBACK_MODE_FAIL)
                        .setPitch(1f).setSpeed(multiplier));
                return true;
            } catch (RuntimeException unsupported) { return false; }
        }
        public boolean rate(int hz) {
            try { return track.setPlaybackRate(hz) == AudioTrack.SUCCESS; }
            catch (RuntimeException unsupported) { return false; }
        }
        long head() { return track.getPlaybackHeadPosition() & 0xffffffffL; }
        void close() {
            try {
                track.pause();
                track.flush();
            } finally { track.release(); }
        }
    }

    private void playPcm(Peer peer, DataInputStream input) throws Exception {
        boolean reading = false;
        long lastRecovery = -1;
        try {
            while (!stopped && !peer.closed) {
                long epoch = publishedEpoch, revision = peer.revision;
                QualityPcm.Mode selected = mode;
                boolean sync = autoSync;
                if (paused && reading) {
                    if (peer.queue.isClosed()) throw new java.io.EOFException("Stream ended");
                    SystemClock.sleep(20);
                    continue;
                }
                main.post(() -> {
                    if (stopped || peer.closed || revision != peer.revision || selected != mode
                            || sync != autoSync || epoch != publishedEpoch) return;
                    peer.mix.buffering();
                    refreshPeers();
                });
                TrackOutput output = new TrackOutput(selected);
                try {
                    if (!reading) {
                        connected(peer);
                        peer.reader = new Thread(() -> {
                            if (!stopped && !peer.closed) readNetwork(peer, input);
                        }, "direct-read-" + peer.index);
                        peer.reader.start();
                        reading = true;
                    }
                    QualityPcm player = new QualityPcm(output, selected, SystemClock.elapsedRealtime(), peer.adb != null);
                    int initialUnderruns = output.underruns();
                    try {
                        render(peer, output, player, selected, epoch, revision, sync, initialUnderruns);
                    } finally {
                        peer.sessionRefills += player.refills();
                        peer.sessionUnderruns += Math.max(0, output.underruns() - initialUnderruns);
                    }
                } catch (java.io.EOFException ended) {
                    throw ended;
                } catch (IOException stalled) {
                    long now = SystemClock.elapsedRealtime();
                    if (lastRecovery >= 0 && now - lastRecovery < 10000) throw stalled;
                    lastRecovery = now;
                    main.post(() -> {
                        if (!stopped && !peer.closed) temporaryNotice("Reopening audio output…");
                    });
                } finally {
                    output.close();
                    // Keep the direct ADB reserve across preset changes. Pause
                    // already clears the queue, and catch-up is a separate command.
                    if (revision == peer.revision && peer.adb == null && sync == autoSync && !sync) peer.queue.clear();
                }
            }
        } finally {
            // Give the final Stop key a chance to reach the sender before the socket closes.
            if (peer.stopping) peer.sent.await(1200, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private int periodicMinutes() {
        if (!option("periodicSync", true)) return 0;
        return AudioRecovery.Periodic.interval(getSharedPreferences("direct", MODE_PRIVATE)
                .getInt("periodicMinutes", 7));
    }

    private void render(Peer peer, TrackOutput output, QualityPcm player, QualityPcm.Mode selected,
                        long epoch, long revision, boolean sync, int initialUnderruns) throws Exception {
        long startedAt = SystemClock.elapsedRealtime(), sampleAt = startedAt, received = peer.received, head = output.head();
        boolean directAdb = peer.adb != null;
        peer.traffic.reset();
        if (peer.sessionStart == 0) peer.sessionStart = startedAt;
        peer.arrivals.beginWindow();
        long lastDropped = peer.queue.droppedFrames();
        if (sync) player.enableSync();
        AudioRecovery.Startup startup = new AudioRecovery.Startup();
        AudioRecovery.Periodic periodic = new AudioRecovery.Periodic();
        AdaptiveOpus policy = new AdaptiveOpus();
        int lastRefills = 0;
        int underruns = initialUnderruns;
        float gain = 1f;
        while (!stopped && !paused && !peer.closed && epoch == publishedEpoch
                && revision == peer.revision && mode == selected && sync == autoSync) {
            float volume = peer.mix.gain((ready | (1 << peer.index)) == 3);
            if (gain != volume) { output.track.setVolume(volume); gain = volume; }
            long now = SystemClock.elapsedRealtime();
            int gap = (!directAdb || peer.gapAt >= startedAt) && now - peer.gapAt < 1000 ? peer.gap : 0;
            if (!player.pump(peer.queue, now, gap, channels, reduceClicks)) SystemClock.sleep(1);
            long elapsed = now - sampleAt;
            if (elapsed < 2000) continue;
            long incoming = peer.received, played = output.head();
            int total = output.underruns();
            String signal = peer.lastRead == 0 || now - peer.lastRead > 250 ? "Waiting for data"
                    : now - peer.lastAudible > 250 ? "Silent samples" : "Audio";
            int queued = Math.round(peer.queue.depth() * 128 / 48f);
            boolean unstable = player.priming() || total != underruns || player.refills() != lastRefills
                    || peer.lastLongGap > sampleAt || peer.stopping;
            int minutes = periodicMinutes();
            if (peer.startupUntil > now) {
                int target = player.targetMs();
                AudioRecovery.Startup.Decision decision = startup.sample(elapsed, incoming - received,
                        (played - head) & 0xffffffffL, queued - target,
                        unstable);
                if (decision != AudioRecovery.Startup.Decision.WAIT) main.post(() -> {
                    if (stopped || paused || peer.closed || slots[peer.index] != peer
                            || revision != peer.revision || selected != mode || sync != autoSync
                            || epoch != publishedEpoch || peer.startupUntil <= SystemClock.elapsedRealtime()) return;
                    peer.startupUntil = 0;
                    if (decision == AudioRecovery.Startup.Decision.SYNC && option("startupSync", true)
                            && peer.queue.depth() * 128 / 48 >= target + 120) {
                        restart(peer.index, false, true);
                        temporaryNotice("Synced source " + (peer.index + 1) + " after connecting.");
                    }
                });
            } else if (periodic.sample(minutes, elapsed, incoming - received, (played - head) & 0xffffffffL,
                    queued - player.targetMs(), unstable)) {
                int target = player.targetMs();
                main.post(() -> {
                    if (stopped || paused || peer.closed || peer.stopping || !peer.connected || slots[peer.index] != peer
                            || revision != peer.revision || selected != mode || sync != autoSync
                            || epoch != publishedEpoch || minutes != periodicMinutes()
                            || peer.lastLongGap > now || peer.queue.depth() * 128 / 48 < target + 120) return;
                    restart(peer.index, false, true);
                    temporaryNotice("Periodic sync · Source " + (peer.index + 1));
                });
            }
            String adjustment = !sync ? " · Rate adjustment " + player.correctionHz() + " Hz"
                    : "\n" + (player.softwareSync() ? "Software sync · " : "") + (player.speedPermille() > 1000 ? "Catching up" : "Monitoring")
                            + " · Excess " + Math.max(0, queued - player.targetMs()) + " ms · "
                            + String.format(java.util.Locale.ROOT, "%.3f×", player.speedPermille() / 1000f);
            if (directAdb && now - Math.max(startedAt, peer.lastRead) >= 3000) {
                signal = now - peer.traffic.lastPacket >= 3000 ? (peer.traffic.tcp ? "No TCP audio packets" : "No ADB audio packets")
                        : "Packets received, waiting for decoded audio";
                signal += " · Hold Restart to reconnect";
            } else if (incoming > received && played == head && !player.priming()) {
                signal = "Audio received, output stalled";
            }
            int pending = AudioTiming.pendingMs(output.writtenFrames, played, output.track.getBufferSizeInFrames());
            long dropped, quietDropped;
            synchronized (peer.queue) {
                dropped = peer.queue.droppedFrames();
                quietDropped = peer.queue.quietDroppedFrames();
            }
            OpusInput decoder = peer.timing;
            int[] timing = decoder == null ? null : decoder.sampleTimes();
            boolean interrupted = total > underruns || player.refills() > lastRefills || dropped > lastDropped;
            String state = player.priming() ? "Buffering…" : ConnectionHealth.playback(interrupted, unstable);
            String summary = state + " · " + (queued + pending) + " ms local delay";
            String bitrate = peer.opus && peer.opusBitrate > 0 ? "Target " + peer.opusBitrate / 1000 + " kbps · " : "";
            String metrics = (peer.opus ? "Opus · " + bitrate : directAdb ? "PCM · " : "") + signal + " · track=" + output.track.getPlayState() + (player.priming() ? " · Buffering" : "")
                    + " · Est. local delay " + (queued + pending) + " ms"
                    + "\nPlayback · " + state
                    + "\nQueue " + queued + " ms · Target " + player.targetMs() + " ms · Output " + pending + " ms"
                    + adjustment
                    + (timing == null ? "" : "\nOpus max read " + timing[0] + " ms · Decode " + timing[1] + " ms")
                    + "\nLast " + Math.round(elapsed / 1000f) + " s · " + peer.arrivals.window()
                    + "\nIn " + (incoming - received) * 1000 / elapsed
                    + " · Played " + ((played - head) & 0xffffffffL) * 1000 / elapsed + " frames/s"
                    + "\nUnderruns " + (total - underruns) + " · Refills " + (player.refills() - lastRefills)
                    + " · Dropped frames " + (dropped - lastDropped)
                    + "\nSession " + AudioTiming.duration(now - peer.sessionStart) + " · " + peer.arrivals.summary()
                    + "\nUnderruns " + (peer.sessionUnderruns + total - initialUnderruns)
                    + " · Refills " + (peer.sessionRefills + player.refills())
                    + " · Dropped frames " + dropped + " (" + quietDropped + " quiet)"
                    + (directAdb ? "\n" + peer.traffic.sample(elapsed) : "")
                    + (reduceClicks ? " · Samples smoothed " + player.repaired() : "");
            lastRefills = player.refills();
            lastDropped = dropped;
            received = incoming;
            head = played;
            sampleAt = now;
            underruns = total;
            main.post(() -> {
                if (stopped || peer.closed || peer.revision != revision || selected != mode || sync != autoSync || epoch != publishedEpoch) return;
                logPlayback();
                logPeer(peer, metrics + "\n" + ConnectionHealth.snapshot(this));
                if (directAdb && peer.fixedRate == 0 && timing != null && (selected == QualityPcm.Mode.ADAPTIVE || (peer.retry != null && peer.retry.hasExtra("opusLimit")))
                        && !paused && !peer.stopping && peer.connected && peer.retry != null
                        && peer.voice == null && !peer.mix.micPending && !peer.mix.microphone) {
                    Peer other = slots[1 - peer.index];
                    if (other != null && !other.connected) return;
                    int ceiling = LocalAdb.opusBitrate(slots[1 - peer.index] != null);
                    int rate = selected != QualityPcm.Mode.ADAPTIVE ? ceiling : policy.sample(elapsed, interrupted, timing[0], peer.opusBitrate, ceiling);
                    if (rate != peer.opusBitrate) {
                        logPeer(peer, "Adaptive Opus reconnect at " + rate);
                        peer.retry = new Intent(peer.retry);
                        if (rate == ceiling) peer.retry.removeExtra("opusLimit");
                        else peer.retry.putExtra("opusLimit", rate);
                        replace(peer, 0);
                        return;
                    }
                }
                peer.mix.health = summary;
                peer.mix.counters = metrics;
                refreshPeers();
            });
        }
    }

    private void pauseAndClose(Peer peer) {
        peer.stopping = true;
        controls.execute(() -> {
            try { peer.send('S'); }
            finally { peer.sent.countDown(); peer.close(); }
        });
        main.postDelayed(() -> { if (!peer.closed) peer.close(); }, 1200);
    }

    @Override public void onTaskRemoved(Intent rootIntent) {
        AppLog.event(this, "Audio task removed");
        super.onTaskRemoved(rootIntent);
    }

    @Override public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        AppLog.event(this, "Audio memory pressure level=" + level);
    }

    @Override public void onDestroy() {
        checkpoint();
        boolean recover = active && receiving && !paused && stopReason == null
                && reconnectable != 0 && ListeningRecovery.enabled(this);
        AppLog.event(this, "Shutdown · " + ListeningRecovery.battery(this)
                + " · recover=" + recover + " · reusable mask=" + reconnectable
                + " · CPU lock=" + (cpu != null && cpu.isHeld()));
        AppLog.event(this, "Service destroyed · " + (stopReason == null ? "No recorded stop request" : stopReason)
                + " · ready mask=" + ready + " · paused=" + paused);
        if (!recover && receiving && option("pauseStop", true))
            for (Peer peer : slots) if (peer != null && peer.connected) peer.stopping = true;
        stopped = true;
        if (focus != null) focus.close();
        // Ending a share only releases capture. Only listeners may request a source pause.
        for (Peer peer : slots) if (peer != null) {
            if (!recover && receiving && peer.connected && option("pauseStop", true)) pauseAndClose(peer);
            else peer.close();
        }
        controls.shutdown();
        metadata.shutdownNow();
        adbSources = opusSources = reconnectable = 0;
        closeSecond();
        if (player != null) {
            player.release();
            player = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
        captureStats = "";
        ready = occupied = 0;
        mixes[0] = mixes[1] = null;
        paused = false;
        notice = "";
        receiving = false;
        active = false;
        invitation = "";
        if (status.startsWith("Sending") || status.startsWith("Receiving") || status.contains("…")
                || status.startsWith("Waiting")) status = stopReason != null ? stopReason : "Audio service ended unexpectedly. Save the log in FAQ & Help.";
        updateWifiLock(false);
        if (cpu != null && cpu.isHeld()) cpu.release();
        if (projection != null) projection.stop();
        super.onDestroy();
        if (recover) ListeningRecovery.restart(getApplicationContext());
    }
}
