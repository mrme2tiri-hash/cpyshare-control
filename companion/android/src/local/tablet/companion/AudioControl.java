package local.tablet.companion;

import android.content.*;
import android.media.*;
import android.os.*;
import android.view.KeyEvent;
import javax.net.ssl.*;
import java.io.*;

/** Optional reverse channel, negotiated before the existing pinned TLS handshake.
 * Never send controls before the authenticated PCM1 response. */
final class AudioControl {
    private static final String PROTOCOL = "cpyshare-media/1";

    private static final String REMOTE = "cpyshare-media/2";

    private static final String METADATA = "cpyshare-media/3";

    static boolean metadata(SSLSocket socket) {
        try { return METADATA.equals(socket.getApplicationProtocol()); }
        catch (UnsupportedOperationException ignored) { return false; }
    }

    static boolean remote(SSLSocket socket) {
        try { return metadata(socket) || REMOTE.equals(socket.getApplicationProtocol()); }
        catch (UnsupportedOperationException ignored) { return false; }
    }

    static void offer(SSLSocket socket, boolean remote, boolean bridge) {
        try {
            SSLParameters params = socket.getSSLParameters();
            params.setApplicationProtocols(bridge ? new String[]{METADATA, REMOTE, PROTOCOL}
                    : remote ? new String[]{REMOTE, PROTOCOL} : new String[]{PROTOCOL});
            socket.setSSLParameters(params);
        } catch (UnsupportedOperationException ignored) { }
    }

    static boolean supported(SSLSocket socket) {
        try { return remote(socket) || PROTOCOL.equals(socket.getApplicationProtocol()); }
        catch (UnsupportedOperationException ignored) { return false; }
    }

    // Manual transport keys are distinct from interruption P/G/S messages.
    static int mediaKey(int command) {
        switch (command) {
            case 'p': return KeyEvent.KEYCODE_MEDIA_PLAY;
            case 's': return KeyEvent.KEYCODE_MEDIA_PAUSE;
            case 'b': return KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            case 'n': return KeyEvent.KEYCODE_MEDIA_NEXT;
            case 'r': return KeyEvent.KEYCODE_MEDIA_REWIND;
            case 'f': return KeyEvent.KEYCODE_MEDIA_FAST_FORWARD;
            default: return 0;
        }
    }

    static void dispatch(Context context, boolean play) {
        dispatch(context, play ? KeyEvent.KEYCODE_MEDIA_PLAY : KeyEvent.KEYCODE_MEDIA_PAUSE);
    }

    static void dispatch(Context context, int key) {
        try {
            AudioManager audio = context.getSystemService(AudioManager.class);
            audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
            audio.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
        } catch (RuntimeException unavailable) { }
    }

    private final DirectAudioService owner;
    private final AudioManager audio;
    private final AudioFocusRequest focus;
    private boolean interrupted, registered;
    private final BroadcastReceiver unplugged = new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) {
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(i.getAction())) { AppLog.event(c, "Audio output disconnected"); interrupt(false); }
        }
    };

    AudioControl(DirectAudioService service) {
        owner = service;
        audio = owner.getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setOnAudioFocusChangeListener(change -> {
                    AppLog.event(owner, "Audio focus change=" + change);
                    if (change == AudioManager.AUDIOFOCUS_GAIN) {
                        if (interrupted && owner.option("resume", false)) owner.setPaused(false);
                        interrupted = false;
                    } else if (change == AudioManager.AUDIOFOCUS_LOSS ||
                               change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                        interrupt(change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
                    }
                }, new Handler(Looper.getMainLooper())).build();
        IntentFilter filter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
        try {
            if (Build.VERSION.SDK_INT >= 33) owner.registerReceiver(unplugged, filter, Context.RECEIVER_NOT_EXPORTED);
            else owner.registerReceiver(unplugged, filter);
            registered = true;
        } catch (RuntimeException ignored) { }
        request();
    }

    void request() {
        interrupted = false;
        try { audio.requestAudioFocus(focus); } catch (RuntimeException ignored) { }
    }

    private void interrupt(boolean temporary) {
        if (!temporary) interrupted = false;
        if (DirectAudioService.paused) return;
        interrupted = temporary;
        owner.interruptPlayback();
    }

    void close() {
        if (registered) owner.unregisterReceiver(unplugged);
        audio.abandonAudioFocusRequest(focus);
    }
}
