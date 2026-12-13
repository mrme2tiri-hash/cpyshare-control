package local.tablet.companion;

import static org.junit.Assert.*;

import android.app.Notification;
import android.media.AudioTrack;
import org.robolectric.Robolectric;
import org.robolectric.Shadows;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {29, 30, 34, 35})
public class SpeakerServiceTest {
    @Test public void notificationHasDistinctLivePlaybackActions() {
        SpeakerService service = Robolectric.buildService(SpeakerService.class).create().get();
        Notification running = service.notification(false);
        Notification paused = service.notification(true);
        assertEquals("Pause", running.actions[0].title.toString());
        assertEquals("Play", paused.actions[0].title.toString());
        assertEquals("pause", Shadows.shadowOf(running.actions[0].actionIntent).getSavedIntent().getAction());
        assertEquals("play", Shadows.shadowOf(paused.actions[0].actionIntent).getSavedIntent().getAction());
        assertEquals("stop", Shadows.shadowOf(paused.actions[1].actionIntent).getSavedIntent().getAction());
        assertNotNull(running.contentIntent);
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
}
