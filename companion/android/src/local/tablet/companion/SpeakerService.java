package local.tablet.companion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.SystemClock;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.Socket;
import org.json.JSONObject;

public final class SpeakerService extends Service {
    private static final String CHANNEL = "pc-playback";
    private static final String STOP = "local.tablet.companion.STOP_AUDIO";
    private static final int STOP_ICON = android.R.drawable.ic_menu_close_clear_cancel;
    static volatile boolean active, paused;
    static volatile String status = "Receive PC audio on this device.";
    private volatile Socket connection;
    private volatile boolean stopped;
    private Thread playback;
    private long retryUntil;
    private MediaSession player;
    private PendingIntent open;

    @Override public IBinder onBind(Intent intent) { return null; }

    private PendingIntent action(String name) {
        return PendingIntent.getService(this, 1, new Intent(this, SpeakerService.class)
                .setAction(name), PendingIntent.FLAG_IMMUTABLE);
    }

    // The local receiver is a live music player. Never expose the PC identity,
    // pairing credentials, a seek bar or a way to start a disconnected stream.
    void startPlayer() {
        AppLog.event(this, "PC speaker starting");
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "PC audio", NotificationManager.IMPORTANCE_LOW));
        open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        player = new MediaSession(this, "Audio Share");
        player.setSessionActivity(open);
        player.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Audio Share")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Live PC audio")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, -1).build());
        player.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { setPaused(false); }
            @Override public void onPause() { setPaused(true); }
            @Override public void onStop() { stopSelf(); }
            @Override public void onCustomAction(String action, Bundle extras) {
                if (STOP.equals(action)) onStop();
            }
        });
        paused = false;
        publishState();
        startForeground(1, notification(false));
        player.setActive(true);
    }

    private void publishState() {
        PlaybackState.Builder state = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP)
                .setState(paused ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN, paused ? 0f : 1f);
        // Android 13+ builds the player buttons from PlaybackState. STOP alone
        // supports transport commands but does not occupy a visible button.
        if (Build.VERSION.SDK_INT >= 33) state.addCustomAction(STOP, "Stop audio", STOP_ICON);
        player.setPlaybackState(state.build());
    }

    private void setPaused(boolean value) {
        if (stopped || player == null || paused == value) return;
        paused = value;
        publishState();
        getSystemService(NotificationManager.class).notify(1, notification(paused));
    }

    Notification notification(boolean pause) {
        int icon = pause ? android.R.drawable.ic_media_play : android.R.drawable.ic_media_pause;
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("Audio Share")
                .setContentText(pause ? "PC audio paused" : "Receiving PC audio")
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setStyle(new Notification.MediaStyle().setMediaSession(player.getSessionToken())
                        .setShowActionsInCompactView(0, 1))
                .setContentIntent(open).setOnlyAlertOnce(true).setOngoing(true)
                .setSmallIcon(pause ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, icon), pause ? "Play" : "Pause",
                        action(pause ? "play" : "pause")).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, STOP_ICON),
                        "Stop audio", action("stop")).build())
                .build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || "stop".equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if ("play".equals(intent.getAction()) || "pause".equals(intent.getAction())) {
            // A stale notification must never start a new unauthenticated listener.
            if (player == null) {
                stopSelf();
            } else {
                setPaused("pause".equals(intent.getAction()));
            }
            return START_NOT_STICKY;
        }
        if (playback != null) return START_NOT_STICKY;
        startPlayer();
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
                    AppLog.event(this, "PC speaker failure " + error.getClass().getSimpleName());
                    if (!stopped) status = error.getMessage();
                    break;
                } catch (IOException error) {
                    AppLog.event(this, "PC speaker failure " + error.getClass().getSimpleName());
                    if (stopped) return;
                    if (SystemClock.elapsedRealtime() >= retryUntil) {
                        status = "Link lost. Start audio again after reconnecting.";
                        break;
                    }
                    status = "Reconnecting audio…";
                    try { Thread.sleep(1500); } catch (InterruptedException done) { return; }
                } catch (Exception error) {
                    AppLog.event(this, "PC speaker failure " + error.getClass().getSimpleName());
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
        return openTrack(LivePcm.MAX_FRAMES);
    }

    static AudioTrack openTrack(int capacityFrames) throws IOException {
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
                .setBufferSizeInBytes(Math.max(capacityFrames * LivePcm.FRAME_BYTES, minBytes));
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
            boolean playing = false;
            while (!stopped) {
                input.readFully(data);
                long now = SystemClock.elapsedRealtime();
                retryUntil = now + 120000;
                // Keep draining the link so resuming starts at the live edge.
                if (paused) {
                    if (playing) {
                        track.pause();
                        track.flush();
                        live.discardPending();
                        playing = false;
                    }
                    continue;
                }
                if (!playing) {
                    track.play();
                    playing = true;
                }
                live.play(data, now);
            }
        } finally {
            track.release();
        }
    }

    @Override public void onDestroy() {
        AppLog.event(this, "PC speaker stopped");
        stopped = true;
        if (player != null) {
            player.setActive(false);
            player.release();
            player = null;
            stopForeground(STOP_FOREGROUND_REMOVE);
        }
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
        paused = false;
        super.onDestroy();
    }
}
