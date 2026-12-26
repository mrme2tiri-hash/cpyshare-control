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

/** Independent of ADB, scrcpy, Audio Share and the remote-control session. */
public final class DirectAudioService extends Service {
    private static final String CHANNEL = "direct-audio";
    static volatile boolean active;
    static volatile String status = "", invitation = "";
    static volatile long lastSignal;
    static volatile String stats = "";
    private PowerManager.WakeLock cpu;
    static volatile boolean receiving, quality, reduceClicks;
    static volatile int channels;
    private volatile AudioServer server;
    private volatile Socket connection;
    private volatile boolean stopped;
    private MediaProjection projection;
    private final Handler main = new Handler(Looper.getMainLooper());

    @Override public IBinder onBind(Intent intent) { return null; }

    private Notification notification(String text) {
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

    private void update(String text) {
        main.post(() -> {
            if (stopped) return;
            status = text;
            getSystemService(NotificationManager.class).notify(2, notification(text));
        });
    }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (intent == null || "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (active) return START_NOT_STICKY;
        lastSignal = 0;
        stats = "";
        android.content.SharedPreferences prefs = getSharedPreferences("direct", MODE_PRIVATE);
        quality = prefs.getBoolean("quality", true);
        reduceClicks = prefs.getBoolean("clicks", false);
        channels = prefs.getInt("channels", ListeningPcm.STEREO);
        active = true;
        boolean send = "send".equals(intent.getAction());
        receiving = !send;
        boolean reconnect = intent.getBooleanExtra("saved", false);
        status = send ? "Preparing a private invite…" : "Connecting…";
        try {
            getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Direct audio", NotificationManager.IMPORTANCE_LOW));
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
        new Thread(() -> {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
            String result = "Stream ended.";
            try {
                AudioInvite saved = reconnect ? AudioPair.load(this, send) : null;
                if (send) sendAudio(intent.getIntExtra("minutes", 0), saved);
                else receiveAudio(reconnect ? saved : new AudioInvite(intent.getStringExtra("invite")), reconnect);
            } catch (SocketTimeoutException timeout) {
                result = reconnect ? "Timed out. Start sharing on the saved sender first."
                        : send ? "Invite expired. Start a new stream." : "Connection timed out.";
            } catch (Exception error) {
                result = reconnect ? "Saved connection failed. Check Wi-Fi and expiry, or pair again if the address changed."
                        : intent.getIntExtra("minutes", 0) > 0 ? "Pairing failed. Check Wi-Fi and device storage, or try a one-time invite."
                        : send ? "Check Wi-Fi and Android capture permission, then try again."
                        : "Stream closed. Check the network and ask for a new invite.";
            } finally {
                closeNetwork();
                final String message = result;
                main.post(() -> {
                    if (!stopped) {
                        status = message;
                        stopSelf();
                    }
                });
            }
        }, "cpyshare-direct").start();
        return START_NOT_STICKY;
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

    private void sendAudio(int minutes, AudioInvite saved) throws Exception {
        try (AudioServer endpoint = new AudioServer(localAddress(), minutes, saved)) {
            server = endpoint;
            if (stopped) return;
            invitation = endpoint.invite;
            update(saved == null ? "Waiting for one receiver · invite valid for 2 minutes"
                    : "Waiting for saved receiver · Tap Listen on your device within 2 minutes");
            try (Socket client = endpoint.accept()) {
                invitation = "";
                if (stopped) return;
                if (saved != null && AudioPair.expiry(this, true) == 0) throw new IOException("Expired");
                AudioPlaybackCaptureConfiguration capture =
                        new AudioPlaybackCaptureConfiguration.Builder(projection)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN).build();
                AudioFormat format = new AudioFormat.Builder().setSampleRate(48000)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
                int minimum = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO,
                        AudioFormat.ENCODING_PCM_16BIT);
                AudioRecord record = new AudioRecord.Builder().setAudioPlaybackCaptureConfig(capture)
                        .setAudioFormat(format).setBufferSizeInBytes(Math.max(16384, minimum)).build();
                try {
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
                    record.startRecording();
                    if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                        throw new IOException("Capture denied.");
                    out.write(new byte[]{'P','C','M','1'});
                    client.setSoTimeout(0);
                    // End promptly when the receiver disconnects, even during silence.
                    new Thread(() -> {
                        try { client.getInputStream().read(); } catch (IOException ignored) { }
                        try { client.close(); } catch (IOException ignored) { }
                    }, "direct-close").start();
                    update("Sending media audio · 48 kHz stereo");
                    byte[] data = new byte[LivePcm.BLOCK_BYTES * 2];
                    while (!stopped) {
                        int n = record.read(data, 0, data.length, AudioRecord.READ_BLOCKING);
                        if (n <= 0 || n % 4 != 0) throw new IOException("Capture stopped.");
                        if (hasSignal(data, n)) lastSignal = SystemClock.elapsedRealtime();
                        out.write(data, 0, n);
                    }
                } finally { record.release(); }
            }
        } finally { if (!stopped) invitation = ""; }
    }

    private void receiveAudio(AudioInvite invite, boolean reconnect) throws Exception {
        try (SSLSocket client = (SSLSocket)Link.socket(invite.pin)) {
            connection = client;
            if (stopped) return;
            client.connect(new InetSocketAddress(invite.address, invite.port), 4000);
            client.setSoTimeout(6000);
            client.setTcpNoDelay(true);
            client.startHandshake();
            if (reconnect && AudioPair.expiry(this, false) == 0) throw new IOException("Expired");
            client.getOutputStream().write(invite.request());
            DataInputStream input = new DataInputStream(client.getInputStream());
            if (invite.minutes > 0) {
                if (input.readInt() != 0x50414952) throw new IOException("Missing pairing response");
                byte[] token = new byte[16];
                input.readFully(token);
                AudioPair.save(this, false, invite, AudioServer.hex(token));
                client.getOutputStream().write(1);
            }
            if (input.readInt() != 0x50434d31) throw new IOException("Invalid format");
            AudioTrack track = SpeakerService.openTrack();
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
                boolean previous = !quality;
                long nextStats = 0;
                while (!stopped) {
                    input.readFully(data);
                    long now = SystemClock.elapsedRealtime();
                    boolean mode = quality;
                    player.play(data, now, mode, channels, reduceClicks);
                    if (mode != previous || nextStats == 0) {
                        previous = mode;
                        update("Receiving · 48 kHz · " + (mode ? "Quality" : "Low latency"));
                        nextStats = 0;
                    }
                    if (now >= nextStats) {
                        stats = "Output buffer " + Math.round(track.getBufferSizeInFrames() / 48f)
                                + " ms · Underruns " + output.underruns()
                                + (mode ? " · Dropped frames " + player.droppedFrames() : "")
                                + (reduceClicks ? " · Samples smoothed " + player.repaired() : "");
                        nextStats = now + 1000;
                    }
                }
            } finally { track.release(); }
        }
    }

    private void closeNetwork() {
        AudioServer endpoint = server;
        if (endpoint != null) endpoint.close();
        Socket socket = connection;
        if (socket != null) try { socket.close(); } catch (IOException ignored) { }
    }

    @Override public void onDestroy() {
        stopped = true;
        receiving = false;
        active = false;
        invitation = "";
        if (status.startsWith("Sending") || status.startsWith("Receiving") || status.contains("…")
                || status.startsWith("Waiting")) status = "Stopped.";
        stats = "";
        if (cpu != null && cpu.isHeld()) cpu.release();
        if (projection != null) projection.stop();
        new Thread(this::closeNetwork).start();
        super.onDestroy();
    }
}
