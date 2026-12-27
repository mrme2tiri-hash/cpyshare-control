package local.tablet.companion;

import static org.junit.Assert.*;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.media.AudioTrack;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import org.robolectric.Robolectric;
import org.robolectric.Shadows;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadow.api.Shadow;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {29, 30, 34, 35}, shadows = SpeakerServiceTest.Session.class)
public class SpeakerServiceTest {
    // Robolectric has no system media service. Capture what the app registers
    // with Android and drive its real callbacks without starting the network.
    @Implements(MediaSession.class)
    public static class Session {
        static Session latest;
        final MediaSession.Token token = Shadow.newInstanceOf(MediaSession.Token.class);
        boolean active, released;
        MediaSession.Callback callback;
        MediaMetadata metadata;
        PlaybackState state;
        @Implementation protected void __constructor__(Context context, String tag) { latest = this; }
        @Implementation protected void setSessionActivity(PendingIntent intent) {}
        @Implementation protected void setCallback(MediaSession.Callback value) { callback = value; }
        @Implementation protected void setMetadata(MediaMetadata value) { metadata = value; }
        @Implementation protected void setPlaybackState(PlaybackState value) { state = value; }
        @Implementation protected MediaSession.Token getSessionToken() { return token; }
        @Implementation protected void setActive(boolean value) { active = value; }
        @Implementation protected void release() { released = true; }
    }

    @Test public void notificationHasDistinctLivePlaybackActions() {
        SpeakerService service = Robolectric.buildService(SpeakerService.class).create().get();
        service.startPlayer();
        Notification running = service.notification(false);
        Notification paused = service.notification(true);
        assertEquals(Notification.CATEGORY_TRANSPORT, running.category);
        assertSame(Session.latest.token, running.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION));
        assertSame(Session.latest.token, paused.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION));
        assertTrue((running.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
        assertTrue((paused.flags & Notification.FLAG_ONLY_ALERT_ONCE) != 0);
        assertEquals("Pause", running.actions[0].title.toString());
        assertEquals("Play", paused.actions[0].title.toString());
        assertEquals("pause", Shadows.shadowOf(running.actions[0].actionIntent).getSavedIntent().getAction());
        assertEquals("play", Shadows.shadowOf(paused.actions[0].actionIntent).getSavedIntent().getAction());
        assertEquals("stop", Shadows.shadowOf(running.actions[1].actionIntent).getSavedIntent().getAction());
        assertEquals("stop", Shadows.shadowOf(paused.actions[1].actionIntent).getSavedIntent().getAction());
        assertNotNull(running.contentIntent);
        service.onDestroy();
    }

    @Test public void playerAndNotificationControlTheSameLiveStream() {
        SpeakerService service = Robolectric.buildService(SpeakerService.class).create().get();
        service.startPlayer();
        Session player = Session.latest;
        assertTrue(player.active);
        assertEquals("Audio Share", player.metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
        assertEquals(PlaybackState.STATE_PLAYING, player.state.getState());
        assertEquals(0, player.state.getActions() & PlaybackState.ACTION_SEEK_TO);
        assertTrue((player.state.getActions() & PlaybackState.ACTION_STOP) != 0);
        player.callback.onPause();
        assertTrue(SpeakerService.paused);
        assertEquals(PlaybackState.STATE_PAUSED, player.state.getState());
        assertTrue(player.active);
        service.onStartCommand(new Intent("play"), 0, 1);
        assertEquals(PlaybackState.STATE_PLAYING, player.state.getState());
        service.onStartCommand(new Intent("pause"), 0, 2);
        assertEquals(PlaybackState.STATE_PAUSED, player.state.getState());
        player.callback.onPlay();
        assertFalse(SpeakerService.paused);
        assertEquals(PlaybackState.STATE_PLAYING, player.state.getState());
        if (Build.VERSION.SDK_INT >= 33) {
            PlaybackState.CustomAction action = player.state.getCustomActions().get(0);
            assertEquals("Stop audio", action.getName());
            player.callback.onCustomAction(action.getAction(), null);
        } else {
            player.callback.onStop();
        }
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
        service.onDestroy();
        assertTrue(player.released && !player.active);
        assertTrue(Shadows.shadowOf(service).isForegroundStopped());
    }

    @Test public void stalePlayDoesNotStartANewPlayer() {
        SpeakerService service = Robolectric.buildService(SpeakerService.class).create().get();
        service.onStartCommand(new Intent("play"), 0, 1);
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
        assertNull(Shadows.shadowOf(service).getLastForegroundNotification());
    }

    @Test public void opensStereoTrackForNonBlockingPlayback() throws Exception {
        AudioTrack track = SpeakerService.openTrack();
        try {
            assertEquals(AudioTrack.STATE_INITIALIZED, track.getState());
            assertEquals(48000, track.getSampleRate());
            assertEquals(2, track.getChannelCount());
            track.setBufferSizeInFrames(384);
            track.play();
            assertTrue(track.getUnderrunCount() >= 0);
            byte[] data = new byte[LivePcm.BLOCK_BYTES];
            int n = track.write(data, 0, data.length, AudioTrack.WRITE_NON_BLOCKING);
            assertTrue(n >= 0 && n <= data.length);
            assertEquals(0, n % LivePcm.FRAME_BYTES);
        } finally {
            track.release();
        }
    }

    @Test public void directAudioPublishesTransportAndStopsCleanly() {
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        service.startPlayer();
        Session player = Session.latest;
        assertTrue(player.active);
        assertEquals("Direct audio", player.metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
        assertEquals(PlaybackState.STATE_PLAYING, player.state.getState());
        assertEquals(0, player.state.getActions() & PlaybackState.ACTION_SEEK_TO);
        player.callback.onPause();
        assertTrue(DirectAudioService.paused);
        assertEquals(PlaybackState.STATE_PAUSED, player.state.getState());
        org.robolectric.shadows.ShadowNotificationManager notifications = Shadows.shadowOf(
                service.getSystemService(android.app.NotificationManager.class));
        Notification notice = notifications.getNotification(2);
        assertSame(player.token, notice.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION));
        assertEquals(Notification.CATEGORY_TRANSPORT, notice.category);
        assertEquals("Play", notice.actions[0].title.toString());
        assertEquals("stop", Shadows.shadowOf(notice.actions[1].actionIntent).getSavedIntent().getAction());
        service.onStartCommand(new Intent("play"),0,2);
        assertFalse(DirectAudioService.paused);
        assertEquals("Pause", notifications.getNotification(2).actions[0].title.toString());
        service.onStartCommand(new Intent("pause"),0,3);
        assertTrue(DirectAudioService.paused);
        player.callback.onPlay();
        assertEquals(PlaybackState.STATE_PLAYING, player.state.getState());
        if (Build.VERSION.SDK_INT >= 33)
            player.callback.onCustomAction(player.state.getCustomActions().get(0).getAction(),null);
        else player.callback.onStop();
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
        service.onDestroy();
        assertTrue(player.released && !player.active);
    }

    @Test public void sourceAndServerActionsStayIndependent() throws Exception {
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        DirectAudioService.active = DirectAudioService.receiving = true;
        service.startPlayer();
        Session player = Session.latest;
        java.lang.reflect.Field field = DirectAudioService.class.getDeclaredField("player");
        field.setAccessible(true);
        DirectPlayer direct = (DirectPlayer)field.get(service);
        DirectAudioService.Mix mix = new DirectAudioService.Mix();
        mix.direct = true;
        mix.slot = 1;
        mix.info = NowPlaying.parse(new org.json.JSONObject().put("title", "Film").put("artist", "Artist")
                .put("duration", 123000).put("position", 51000).put("state", 3).put("speed", 1.0), null);
        DirectAudioService.Peer peer = new DirectAudioService.Peer(1, true, false);
        peer.connected = true;
        peer.mix = mix;
        field = DirectAudioService.class.getDeclaredField("slots");
        field.setAccessible(true);
        ((DirectAudioService.Peer[])field.get(service))[1] = peer;
        direct.publish(mix, false);
        assertEquals("Film",player.metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
        assertEquals("Artist",player.metadata.getString(MediaMetadata.METADATA_KEY_ARTIST));
        assertEquals(123000, player.metadata.getLong(MediaMetadata.METADATA_KEY_DURATION));
        assertTrue(player.state.getPosition() >= 51000);
        assertTrue((player.state.getActions() & PlaybackState.ACTION_SKIP_TO_NEXT) != 0);
        Notification n = direct.notification(false,"");
        assertEquals(5, n.actions.length);
        assertEquals("Film",n.extras.getCharSequence(Notification.EXTRA_TITLE));
        Intent pause = Shadows.shadowOf(n.actions[1].actionIntent).getSavedIntent();
        assertEquals('s', pause.getIntExtra("key", -1));
        assertEquals(1,pause.getIntExtra("slot", -1));
        assertEquals(mix.id,pause.getIntExtra("source",-1));
        player.callback.onPause();
        assertTrue(mix.sourcePaused);
        assertFalse(DirectAudioService.paused);
        player.callback.onPlay();
        assertFalse(mix.sourcePaused);
        assertEquals("Pause server", player.state.getCustomActions().get(0).getName());
        player.callback.onCustomAction("server.pause",null);
        assertTrue(DirectAudioService.paused);
        player.callback.onCustomAction("server.play",null);
        assertFalse(DirectAudioService.paused);
        player.callback.onCustomAction("server.stop",null);
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
        assertFalse(mix.sourcePaused);
        service.onDestroy();
        assertTrue(peer.stopping);
        assertTrue(peer.sent.await(2, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test public void serverStopHonorsDisabledSourcePause() throws Exception {
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        DirectAudioService.active = DirectAudioService.receiving = true;
        service.startPlayer();
        DirectAudioService.Peer peer = new DirectAudioService.Peer(0, true, false);
        peer.connected = true;
        java.lang.reflect.Field field = DirectAudioService.class.getDeclaredField("slots");
        field.setAccessible(true);
        ((DirectAudioService.Peer[])field.get(service))[0] = peer;
        service.getSharedPreferences("direct", 0).edit().putBoolean("pauseStop", false).apply();
        service.onStartCommand(new Intent("server.stop"),0,1);
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
        service.onDestroy();
        assertFalse(peer.stopping);
        assertTrue(peer.closed);
    }

    @Test public void directPlaybackActionsCannotStartCapture() {
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        service.onStartCommand(new Intent("play"),0,1);
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf());
        assertFalse(DirectAudioService.active);
        assertNull(Shadows.shadowOf(service).getLastForegroundNotification());
        service.onDestroy();
    }
}
