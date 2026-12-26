package local.tablet.companion;

import android.app.*;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;

/** One Android transport for all local Direct audio tracks. No remote controls. */
final class DirectPlayer {
    private static final String STOP = "local.tablet.companion.STOP_DIRECT";
    private static final int END = android.R.drawable.ic_menu_close_clear_cancel;
    private final DirectAudioService owner;
    private final MediaSession session;
    private final PendingIntent open;

    DirectPlayer(DirectAudioService service) {
        owner = service;
        open = PendingIntent.getActivity(service, 2, new Intent(service, DirectAudioActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        session = new MediaSession(service, "Direct audio");
        session.setSessionActivity(open);
        session.setMetadata(new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Direct audio")
                .putString(MediaMetadata.METADATA_KEY_ARTIST, "Live Android audio")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, -1).build());
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { owner.setPaused(false); }
            @Override public void onPause() { owner.setPaused(true); }
            @Override public void onStop() { owner.stopSelf(); }
            @Override public void onCustomAction(String action, Bundle extras) {
                if (STOP.equals(action)) onStop();
            }
        });
        publish(false);
        session.setActive(true);
    }

    void publish(boolean paused) {
        PlaybackState.Builder state = new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP)
                .setState(paused ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING,
                        PlaybackState.PLAYBACK_POSITION_UNKNOWN, paused ? 0f : 1f);
        if (Build.VERSION.SDK_INT >= 33) state.addCustomAction(STOP, "Stop audio", END);
        session.setPlaybackState(state.build());
    }

    private Notification.Action button(int icon, String label, String action) {
        PendingIntent command = PendingIntent.getService(owner, 2, new Intent(owner, DirectAudioService.class)
                .setAction(action), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Action.Builder(Icon.createWithResource(owner, icon), label, command).build();
    }

    Notification notification(boolean paused, String text) {
        return new Notification.Builder(owner, DirectAudioService.CHANNEL)
                .setContentTitle("Direct audio").setContentText(paused ? "Playback paused" : text)
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .setSmallIcon(paused ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play)
                .setCategory(Notification.CATEGORY_TRANSPORT)
                .setStyle(new Notification.MediaStyle().setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1))
                .addAction(paused ? button(android.R.drawable.ic_media_play, "Play", "play")
                        : button(android.R.drawable.ic_media_pause, "Pause", "pause"))
                .addAction(button(END, "Stop audio", "stop")).build();
    }

    void release() {
        session.setActive(false);
        session.release();
    }
}
