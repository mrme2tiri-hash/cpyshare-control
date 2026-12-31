package local.tablet.companion;

import android.app.*;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Bundle;

/** Source transport and independent local stream actions for one source. */
final class DirectPlayer {
    private static final String STOP = "server.stop", PAUSE = "server.pause", RESUME = "server.play";
    private static final int END = android.R.drawable.ic_menu_close_clear_cancel;
    private static final int PLAY = android.R.drawable.ic_media_play, HOLD = android.R.drawable.ic_media_pause;
    private static final int NEXT = android.R.drawable.ic_media_next, PREVIOUS = android.R.drawable.ic_media_previous;
    private final DirectAudioService owner;
    private final MediaSession session;
    private final PendingIntent open;
    private DirectAudioService.Mix source, other;
    private String title, artist;
    private boolean released;

    DirectAudioService.Mix source() { return source; }

    DirectPlayer(DirectAudioService service) {
        owner = service;
        open = PendingIntent.getActivity(service, 2, new Intent(service, DirectAudioActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE);
        session = new MediaSession(service, "Direct audio");
        session.setSessionActivity(open);
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() {
                if (released) return;
                if (source == null) owner.setPaused(false); else owner.sourceKey(source, 'p');
            }
            @Override public void onPause() {
                if (released) return;
                if (source == null) owner.setPaused(true); else owner.sourceKey(source, 's');
            }
            @Override public void onSkipToPrevious() { if (!released) owner.sourceKey(source, 'b'); }
            @Override public void onSkipToNext() { if (!released) owner.sourceKey(source, 'n'); }
            @Override public void onRewind() { if (!released) owner.sourceKey(source, 'r'); }
            @Override public void onFastForward() { if (!released) owner.sourceKey(source, 'f'); }
            @Override public void onStop() { if (!released) owner.stopServer(); }
            @Override public void onCustomAction(String action, Bundle extras) {
                if (released) return;
                if (other != null && switchAction().equals(action)) owner.selectSource(other);
                else if (STOP.equals(action)) onStop();
                else if (PAUSE.equals(action) || RESUME.equals(action)) owner.pauseServer(PAUSE.equals(action));
            }
        });
        publish(null, false);
        session.setActive(true);
    }

    private int serverIcon(String name, int fallback) {
        int resource = owner.getResources().getIdentifier("server_" + name, "drawable", owner.getPackageName());
        return resource != 0 ? resource : fallback;
    }

    void publish(DirectAudioService.Mix mix, boolean paused) {
        publish(mix, paused, null);
    }

    // Name the destination explicitly so a delayed duplicate command cannot
    // flip back or target a new device that has taken the same slot.
    private String switchAction() { return "focus." + other.id; }
    private String switchLabel() { return "Switch to source " + (other.slot + 1); }
    private int switchIcon() { return serverIcon("switch", android.R.drawable.ic_menu_rotate); }

    void publish(DirectAudioService.Mix mix, boolean paused, DirectAudioService.Mix alternate) {
        boolean switched = source != mix;
        source = mix;
        other = alternate;
        NowPlaying info = mix == null ? null : mix.info;
        String label = mix == null ? "Direct audio" : "Source " + (mix.slot + 1);
        title = info != null && !info.title.isEmpty() ? info.title
                : info != null && !info.label.isEmpty() ? info.label
                : info != null && !info.app.isEmpty() ? info.app : label;
        artist = info != null && !info.artist.isEmpty() ? info.artist : mix == null ? "Live Android audio" : "Sharing device";
        if (info != null && !info.label.isEmpty() && !title.equals(info.label))
            artist = info.artist.isEmpty() ? info.label : info.artist + " · " + info.label;
        // Some Android players hide notification subtext, so identify both
        // sessions in the metadata as well, even for identical tracks.
        if (other != null) artist = label + " · " + artist;
        MediaMetadata.Builder metadata = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, info == null ? -1 : info.duration);
        if (info != null && info.art != null) metadata.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, info.art)
                .putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, info.art);
        session.setMetadata(metadata.build());

        publishState(paused);
        if (switched && mix != null) AppLog.event(owner, "Media source=" + (mix.slot + 1)
                + " · " + (info == null ? "awaiting timing" : info.timing()));
    }

    // Re-anchor Android's progress clock without rebuilding artwork or the notification.
    void refreshTiming(boolean paused) {
        if (released || source == null || source.info == null) return;
        MediaMetadata published = session.getController().getMetadata();
        if (source.info.duration > 0 && (published == null
                || published.getLong(MediaMetadata.METADATA_KEY_DURATION) != source.info.duration)) {
            AppLog.event(owner, "Refreshing missing or stale session duration");
            publish(source, paused, other);
        } else publishState(paused);
    }

    private void publishState(boolean paused) {
        DirectAudioService.Mix mix = source;
        NowPlaying info = mix == null ? null : mix.info;
        long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP;
        if (mix != null) actions |= PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SKIP_TO_NEXT;
        boolean held = mix == null ? paused : mix.sourcePaused;
        int state = held ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING;
        if (info != null && info.state != 0 && info.state != PlaybackState.STATE_PLAYING
                && info.state != PlaybackState.STATE_PAUSED) state = info.state;
        PlaybackState.Builder playback = new PlaybackState.Builder().setActions(actions)
                .setState(state, info == null ? PlaybackState.PLAYBACK_POSITION_UNKNOWN : info.currentPosition(),
                        state != PlaybackState.STATE_PLAYING ? 0f : info == null ? 1f : info.speed);
        // Android 13+ usually shows only two custom actions beside transport.
        if (other != null) playback.addCustomAction(switchAction(), switchLabel(), switchIcon());
        if (mix != null) playback.addCustomAction(paused ? RESUME : PAUSE,
                paused ? "Resume server" : "Pause server",
                paused ? serverIcon("play", PLAY) : serverIcon("pause", HOLD));
        if (mix != null || Build.VERSION.SDK_INT >= 33)
            playback.addCustomAction(STOP, mix == null ? "Stop audio" : "Stop server", serverIcon("stop", END));
        session.setPlaybackState(playback.build());
    }

    private PendingIntent command(DirectAudioService.Mix mix, String action) {
        Intent intent = new Intent(owner, DirectAudioService.class).setAction(action);
        if (mix != null) {
            intent.putExtra("slot", mix.slot).putExtra("source", mix.id);
            if (!"source.select".equals(action)) intent.putExtra("key", (int)action.charAt(action.length() - 1));
        }
        return PendingIntent.getService(owner, mix == null ? 2 : mix.id, intent, PendingIntent.FLAG_IMMUTABLE);
    }

    private Notification.Action button(int icon, String label, String action) {
        return new Notification.Action.Builder(Icon.createWithResource(owner, icon), label, command(null, action)).build();
    }

    private void addTransport(Notification.Builder n, DirectAudioService.Mix mix) {
        if (mix.info != null && mix.info.art != null) n.setLargeIcon(mix.info.art);
        n.addAction(new Notification.Action.Builder(Icon.createWithResource(owner, PREVIOUS),
                    "Previous", command(mix, "source.b")).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(owner, mix.sourcePaused ? PLAY : HOLD),
                    mix.sourcePaused ? "Play source" : "Pause source", command(mix, mix.sourcePaused ? "source.p" : "source.s")).build())
                .addAction(new Notification.Action.Builder(Icon.createWithResource(owner, NEXT),
                    "Next", command(mix, "source.n")).build());
    }

    Notification otherNotification(DirectAudioService.Mix mix) {
        NowPlaying info = mix.info;
        String label = "Source " + (mix.slot + 1);
        String track = info == null || info.title.isEmpty() ? "Sharing device" : info.title;
        String by = info == null ? "" : info.artist.isEmpty() ? info.label : info.artist;
        Notification.Builder n = new Notification.Builder(owner, DirectAudioService.CHANNEL)
                .setSmallIcon(mix.sourcePaused ? HOLD : PLAY).setOnlyAlertOnce(true).setOngoing(true)
                .setShowWhen(false).setContentTitle(label + " · " + track)
                .setContentText(by.isEmpty() ? (mix.sourcePaused ? "Paused" : "Playing") : by)
                .setSubText("Tap to switch player").setContentIntent(command(mix, "source.select"));
        addTransport(n, mix);
        return n.build();
    }

    Notification notification(boolean paused, String text) {
        Notification.MediaStyle style = new Notification.MediaStyle().setMediaSession(session.getSessionToken());
        Notification.Builder n = new Notification.Builder(owner, DirectAudioService.CHANNEL)
                .setContentTitle(title).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .setSmallIcon(paused ? HOLD : PLAY).setCategory(Notification.CATEGORY_TRANSPORT);
        if (source == null) {
            n.setContentText(paused ? "Playback paused" : text)
                    .addAction(paused ? button(PLAY, "Play", "play") : button(HOLD, "Pause", "pause"))
                    .addAction(button(END, "Stop audio", "stop"));
            style.setShowActionsInCompactView(0, 1);
        } else {
            addTransport(n, source);
            n.setContentText(artist).setSubText("Source " + (source.slot + 1) + (paused ? " · Server paused" : " · Server on"));
            if (other != null) n.addAction(new Notification.Action.Builder(Icon.createWithResource(owner, switchIcon()),
                    switchLabel(), command(other, "source.select")).build());
            n.addAction(paused ? button(serverIcon("play", PLAY), "Resume server", RESUME)
                    : button(serverIcon("pause", HOLD), "Pause server", PAUSE));
            if (other == null) n.addAction(button(serverIcon("stop", END), "Stop server", STOP));
            style.setShowActionsInCompactView(other == null ? 0 : 3, 1, 2);
        }
        return n.setStyle(style).build();
    }

    String diagnostics() {
        PlaybackState state = session.getController().getPlaybackState();
        MediaMetadata metadata = session.getController().getMetadata();
        return "controller positionMs=" + (state == null ? -1 : state.getPosition())
                + " durationMs=" + (metadata == null || !metadata.containsKey(MediaMetadata.METADATA_KEY_DURATION)
                    ? -1 : metadata.getLong(MediaMetadata.METADATA_KEY_DURATION))
                + " · session active=" + session.isActive() + " · state=" + (state == null ? -1 : state.getState())
                + " · selected=" + (source == null ? 0 : source.slot + 1);
    }

    void release() {
        released = true;
        session.setActive(false);
        session.release();
    }
}
