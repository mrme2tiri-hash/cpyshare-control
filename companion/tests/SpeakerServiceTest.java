package local.tablet.companion;

import static org.junit.Assert.*;

import android.media.AudioTrack;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {29, 30, 34, 35})
public class SpeakerServiceTest {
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
