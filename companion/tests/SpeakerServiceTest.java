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
    @Test public void partialTimingIsBoundedAndLocalToOneSource() throws Exception {
        NowPlaying.Timeline first = new NowPlaying.Timeline();
        NowPlaying.Timeline second = new NowPlaying.Timeline();
        org.json.JSONObject value = new org.json.JSONObject().put("title", "Clip")
                .put("app", "player").put("artist", "Artist").put("state", 2);
        NowPlaying partial = NowPlaying.parse(value, null);
        NowPlaying complete = NowPlaying.parse(value.put("duration", 90000).put("position", 12000), null);
        first.merge(complete);
        NowPlaying held = first.merge(partial);
        assertEquals(90000, held.duration);
        assertEquals(12000, held.position);
        assertEquals(-1, second.merge(partial).duration);
        android.os.SystemClock.sleep(6000);
        held = first.merge(partial);
        assertEquals(-1, held.position);
        assertEquals(90000, held.duration);
        android.os.SystemClock.sleep(25000);
        assertEquals(-1, first.merge(partial).duration);
        first.merge(complete);
        value.remove("position");
        value.remove("duration");
        assertEquals(-1, first.merge(NowPlaying.parse(value.put("title", "Next"), null)).duration);
        first.merge(complete);
        assertEquals(-1, first.merge(NowPlaying.parse(value.put("title", "Clip").put("app", "other"), null)).duration);
        first.merge(complete);
        assertEquals(-1, first.merge(NowPlaying.parse(value.put("app", "player").put("duration", 5000), null)).position);
    }

    @Test public void switchingAndSeekingPublishSelectedTiming() throws Exception {
        DirectAudioService owner = Robolectric.buildService(DirectAudioService.class).create().get();
        DirectPlayer player = new DirectPlayer(owner);
        DirectAudioService.Mix a = new DirectAudioService.Mix(), b = new DirectAudioService.Mix();
        b.slot = 1;
        org.json.JSONObject data = new org.json.JSONObject().put("state", 2).put("title", "Same title");
        a.info = NowPlaying.parse(data.put("position", 23000).put("duration", 64000), null);
        b.info = NowPlaying.parse(data.put("position", 4000).put("duration", 18000), null);
        player.publish(a, false, b);
        player.publish(b, false, a);
        assertEquals(4000, Session.latest.state.getPosition());
        assertEquals(18000, Session.latest.metadata.getLong(MediaMetadata.METADATA_KEY_DURATION));
        b.info = NowPlaying.parse(data.put("position", 9000), null);
        player.publish(b, false, a);
        assertEquals(9000, Session.latest.state.getPosition());
        player.publish(a, false, b);
        assertEquals(23000, Session.latest.state.getPosition());
        assertEquals(64000, Session.latest.metadata.getLong(MediaMetadata.METADATA_KEY_DURATION));
        player.release();
        owner.onDestroy();
    }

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

    private static DirectAudioService.Peer[] peers(DirectAudioService service) throws Exception {
        java.lang.reflect.Field field = DirectAudioService.class.getDeclaredField("slots");
        field.setAccessible(true);
        return (DirectAudioService.Peer[])field.get(service);
    }

    @Test public void twoSourcesHaveSeparateNotificationTargetsAndCanSwap() throws Exception {
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        DirectAudioService.active = DirectAudioService.receiving = true;
        service.startPlayer();
        try {
            Session first = Session.latest;
            DirectAudioService.Peer[] slots = peers(service);
            for (int i = 0; i < 2; i++) {
                DirectAudioService.Peer peer = slots[i] = new DirectAudioService.Peer(i, true, false);
                peer.connected = true;
                peer.mix = new DirectAudioService.Mix();
                peer.mix.direct = true;
                peer.mix.slot = i;
                peer.mix.info = NowPlaying.parse(new org.json.JSONObject().put("title", "Track " + i), null);
            }
            service.pauseServer(true);
            assertSame(first, Session.latest);
            android.app.NotificationManager manager = service.getSystemService(android.app.NotificationManager.class);
            Notification main = Shadows.shadowOf(manager).getNotification(2);
            Notification other = Shadows.shadowOf(manager).getNotification(3);
            assertSame(first.token, main.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION));
            assertFalse(other.extras.containsKey(Notification.EXTRA_MEDIA_SESSION));
            assertEquals("Track 0", main.extras.getCharSequence(Notification.EXTRA_TITLE));
            assertEquals("Source 2 · Track 1", other.extras.getCharSequence(Notification.EXTRA_TITLE));
            assertTrue(first.metadata.getString(MediaMetadata.METADATA_KEY_ARTIST).startsWith("Source 1"));
            assertEquals(3, other.actions.length);
            // The first encoder reconnects at the dual-source bitrate. Keep the same Android session.
            slots[0].connected = false;
            service.pauseServer(false);
            assertSame(first, Session.latest);
            assertFalse(first.released);
            slots[0].connected = true;
            service.pauseServer(true);
            service.selectSource(slots[0].mix);
            assertSame(first, Session.latest);
            for (int i = 0; i < 3; i++) {
                Intent action = Shadows.shadowOf(other.actions[i].actionIntent).getSavedIntent();
                assertEquals(1, action.getIntExtra("slot", -1));
                assertEquals(slots[1].mix.id, action.getIntExtra("source", -1));
                assertEquals("bsn".charAt(i), action.getIntExtra("key", -1));
            }
            first.callback.onCustomAction("server.play", null);
            service.onStartCommand(Shadows.shadowOf(other.actions[1].actionIntent).getSavedIntent(), 0, 1);
            assertTrue(slots[1].mix.sourcePaused);
            assertFalse(slots[0].mix.sourcePaused);
            assertEquals("Play source", Shadows.shadowOf(manager).getNotification(3).actions[1].title);
            Intent promote = Shadows.shadowOf(other.contentIntent).getSavedIntent();
            PlaybackState.CustomAction focus = first.state.getCustomActions().get(0);
            assertEquals("Switch to source 2", focus.getName());
            assertEquals("Switch to source 2", main.actions[3].title);
            first.callback.onCustomAction(focus.getAction(), null);
            first.callback.onCustomAction(focus.getAction(), null);
            assertSame(first, Session.latest);
            assertEquals("Track 1", first.metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
            assertEquals("Switch to source 1", first.state.getCustomActions().get(0).getName());
            assertFalse(DirectAudioService.paused);
            assertFalse(slots[0].mix.sourcePaused);
            assertTrue(slots[1].mix.sourcePaused);
            main = Shadows.shadowOf(manager).getNotification(2);
            service.onStartCommand(Shadows.shadowOf(main.actions[3].actionIntent).getSavedIntent(), 0, 2);
            assertEquals("Track 0", first.metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
            service.onStartCommand(promote, 0, 2);
            Session second = Session.latest;
            assertSame(first, second);
            assertTrue(second.active);
            assertEquals("Track 1", second.metadata.getString(MediaMetadata.METADATA_KEY_TITLE));
            assertEquals(PlaybackState.STATE_PAUSED, second.state.getState());
            other = Shadows.shadowOf(manager).getNotification(3);
            assertEquals("Source 1 · Track 0", other.extras.getCharSequence(Notification.EXTRA_TITLE));
            second.callback.onPlay();
            assertFalse(slots[1].mix.sourcePaused);
            Intent stale = Shadows.shadowOf(other.actions[1].actionIntent).getSavedIntent();
            service.onStartCommand(stale, 0, 3);
            assertTrue(slots[0].mix.sourcePaused);
            assertFalse(slots[1].mix.sourcePaused);
            slots[0].close();
            slots[0] = null;
            service.pauseServer(true);
            assertNull(Shadows.shadowOf(manager).getNotification(3));
            assertEquals("Resume server", second.state.getCustomActions().get(0).getName());
            assertEquals("Stop server", Shadows.shadowOf(manager).getNotification(2).actions[4].title);
            assertSame(second.token, Shadows.shadowOf(manager).getNotification(2).extras
                    .getParcelable(Notification.EXTRA_MEDIA_SESSION));
            slots[0] = new DirectAudioService.Peer(0, true, false);
            slots[0].mix = new DirectAudioService.Mix();
            slots[0].connected = slots[0].mix.direct = true;
            service.pauseServer(false);
            service.onStartCommand(stale, 0, 4);
            assertFalse(slots[0].mix.sourcePaused);
            assertSame(second, Session.latest);
            slots[1].close();
            slots[1] = null;
            service.pauseServer(true);
            assertTrue(second.released);
            assertNull(Shadows.shadowOf(manager).getNotification(3));
            Session.latest.callback.onPause();
            assertTrue(slots[0].mix.sourcePaused);
        } finally { service.onDestroy(); }
    }

    @Test public void tcpLossDoesNotChangeTransportByDefault() throws Exception {
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        DirectAudioService.active = DirectAudioService.receiving = true;
        service.startPlayer();
        try {
            assertFalse(TcpAudio.allowFallback(service));
            DirectAudioService.Peer peer = peers(service)[0] = new DirectAudioService.Peer(0, true, false);
            peer.mix = new DirectAudioService.Mix();
            peer.connected = peer.traffic.tcp = peer.opus = true;
            peer.retry = new Intent().putExtra("adbOpus", true);
            service.getSharedPreferences("direct", 0).edit().putBoolean("pcmFallback", true).apply();
            java.lang.reflect.Method finish = DirectAudioService.class.getDeclaredMethod(
                    "finishPeer", DirectAudioService.Peer.class, String.class);
            finish.setAccessible(true);
            finish.invoke(service, peer, "Stream ended.");
            assertNull(peers(service)[0]);
            assertFalse(peer.retry.hasExtra("tcpFallback"));
            assertTrue(peer.retry.getBooleanExtra("adbOpus", false));
            assertTrue(DirectAudioService.status.contains("TCP audio interrupted"));
        } finally { service.onDestroy(); }
    }

    @Test public void tcpLossRetriesOnlyThatSourceOverAdbWithoutChangingCodec() throws Exception {
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        DirectAudioService.active = DirectAudioService.receiving = true;
        service.startPlayer();
        try {
            service.getSharedPreferences("direct", 0).edit().putBoolean("adbFallback", true).apply();
            DirectAudioService.Peer[] slots = peers(service);
            for (int i = 0; i < 2; i++) {
                slots[i] = new DirectAudioService.Peer(i, true, false);
                slots[i].mix = new DirectAudioService.Mix();
                slots[i].connected = slots[i].traffic.tcp = slots[i].opus = true;
                slots[i].retry = new Intent().putExtra("adbOpus", true);
            }
            java.lang.reflect.Method finish = DirectAudioService.class.getDeclaredMethod(
                    "finishPeer", DirectAudioService.Peer.class, String.class);
            finish.setAccessible(true);
            finish.invoke(service, slots[1], "Stream ended.");
            assertTrue(slots[1].closed);
            assertTrue(slots[1].retry.getBooleanExtra("tcpFallback", false));
            assertTrue(slots[1].retry.getBooleanExtra("adbOpus", false));
            assertFalse(slots[0].closed);
            assertFalse(slots[0].retry.hasExtra("tcpFallback"));
        } finally { service.onDestroy(); }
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

    @Test public void stoppingSenderLeavesLocalPlaybackAlone() {
        DirectAudioService service = Robolectric.buildService(DirectAudioService.class).create().get();
        DirectAudioService.active = true;
        DirectAudioService.receiving = false;
        DirectAudioService.ready = 1;
        service.getSharedPreferences("direct", 0).edit().putBoolean("pauseStop", true).apply();
        var audio = Shadows.shadowOf(service.getSystemService(android.media.AudioManager.class));
        audio.clearDispatchedMediaKeyEvents();
        service.onStartCommand(new Intent("stop").putExtra("screenStop", true),0,1);
        service.onDestroy();
        assertTrue(audio.getDispatchedMediaKeyEvents().isEmpty());
        assertFalse(DirectAudioService.active);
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
