package local.tablet.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import org.json.JSONObject;

public final class SpeakerService extends Service {
    private static final String CHANNEL = "pc-playback";
    static volatile boolean active;
    static volatile String status = "Receive PC audio on this device.";
    private volatile Socket connection;
    private volatile boolean stopped;
    private Thread playback;
    private long retryUntil;

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (playback != null) return START_NOT_STICKY;
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "PC audio",
                NotificationManager.IMPORTANCE_LOW));
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, SpeakerService.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        startForeground(1, new Notification.Builder(this, CHANNEL)
                .setContentTitle("cpyshare control").setContentText("Receiving PC audio")
                .setSmallIcon(android.R.drawable.ic_media_play).setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop audio", stop).build()).build());
        int port = intent.getIntExtra("port", 0);
        String token = intent.getStringExtra("token");
        String pin = intent.getStringExtra("fingerprint");
        status = "Connecting to Audio Share…";
        active = true;
        playback = new Thread(() -> {
            try { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO); }
            catch (SecurityException ignored) { /* Some devices restrict audio priority. */ }
            retryUntil = SystemClock.elapsedRealtime() + 120000;
            while (!stopped) {
                try (Socket client = Link.socket(pin)) {
                    connection = client;
                    if (stopped) return;
                    play(client, port, token);
                } catch (Link.Rejected error) {
                    if (!stopped) status = error.getMessage();
                    break;
                } catch (IOException error) {
                    if (stopped) return;
                    if (SystemClock.elapsedRealtime() >= retryUntil) {
                        status = "Link lost. Start audio again after reconnecting.";
                        break;
                    }
                    status = "Reconnecting audio…";
                    try { Thread.sleep(1500); } catch (InterruptedException done) { return; }
                } catch (Exception error) {
                    if (!stopped) status = "Check audio output and the PC connection.";
                    break;
                } finally {
                    connection = null;
                }
            }
            if (!stopped) stopSelf();
        }, "cpyshare-playback");
        playback.start();
        return START_NOT_STICKY;
    }

    static AudioTrack openTrack() throws IOException {
        AudioFormat pcm = new AudioFormat.Builder().setSampleRate(LivePcm.RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        int minBytes = AudioTrack.getMinBufferSize(LivePcm.RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBytes <= 0) throw new IOException("Stereo output unavailable.");
        AudioAttributes media = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE).build();
        AudioTrack.Builder builder = new AudioTrack.Builder().setAudioFormat(pcm).setAudioAttributes(media)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(Math.max(LivePcm.MAX_FRAMES * LivePcm.FRAME_BYTES, minBytes));
        try {
            return builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build();
        } catch (UnsupportedOperationException unavailable) {
            // build() can add the low-latency flag to the builder's attributes.
            return builder.setAudioAttributes(media).setPerformanceMode(AudioTrack.PERFORMANCE_MODE_NONE).build();
        }
    }

    private int framesPerBurst() {
        AudioManager audio = getSystemService(AudioManager.class);
        if (audio == null) return 0;
        try { return Integer.parseInt(audio.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)); }
        catch (NumberFormatException unavailable) { return 0; }
    }

    private void play(Socket client, int port, String token) throws Exception {
        // Allocate the device before asking the PC to start sending live data.
        AudioTrack track = openTrack();
        try {
            JSONObject format = Link.send(client, port, token + " listen");
            if (!"s16le/48000/2".equals(format.optString("audio"))) {
                throw new IOException("Unexpected PC audio format.");
            }
            client.setSoTimeout(15000);
            LivePcm live = new LivePcm(new LivePcm.Output() {
                public int write(byte[] pcm, int bytes) {
                    return track.write(pcm, 0, bytes, AudioTrack.WRITE_NON_BLOCKING);
                }
                public int underruns() { return track.getUnderrunCount(); }
                public void setBufferFrames(int frames) {
                    track.setBufferSizeInFrames(frames);
                    int ms = Math.round(track.getBufferSizeInFrames() * 1000f / LivePcm.RATE);
                    if (!stopped) status = "Listening · 48 kHz stereo · " + ms + " ms buffer";
                }
            }, framesPerBurst());
            DataInputStream input = new DataInputStream(client.getInputStream());
            byte[] data = new byte[LivePcm.BLOCK_BYTES];
            track.play();
            while (!stopped) {
                input.readFully(data);
                long now = SystemClock.elapsedRealtime();
                retryUntil = now + 120000;
                live.play(data, now);
            }
        } finally {
            track.release();
        }
    }

    @Override public void onDestroy() {
        stopped = true;
        if (playback != null) playback.interrupt();
        Socket old = connection;
        connection = null;
        if (old != null) {
            try { old.close(); } catch (IOException ignored) {}
        }
        if (status.startsWith("Listening") || status.startsWith("Connecting") || status.startsWith("Reconnecting")) {
            status = "Receive PC audio on this device.";
        }
        active = false;
        super.onDestroy();
    }
}
