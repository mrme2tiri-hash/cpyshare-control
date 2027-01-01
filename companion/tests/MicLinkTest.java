package local.tablet.companion;

import static org.junit.Assert.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;

public class MicLinkTest {
    private static byte[] stereo(int left, int right) {
        return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short)left).putShort((short)right).array();
    }

    @Test public void independentLevels() {
        byte[] frame = stereo(1000,-1000);
        MicLink.mixStereo(frame, stereo(2000,2000), 50, 25);
        assertArrayEquals(stereo(1000,0), frame);
        MicLink.mixStereo(frame, stereo(-500,500), 0, 100);
        assertArrayEquals(stereo(-500,500), frame);
    }
    @Test public void missingMicDoesNotBlockMedia() {
        byte[] frame = stereo(6000,-6000);
        MicLink.mixStereo(frame, null, 50, 95);
        assertArrayEquals(stereo(3000,-3000), frame);
    }
    @Test public void noWrap() {
        byte[] frame = stereo(30000,-30000);
        MicLink.mixStereo(frame, stereo(28000,-28000), 100, 100);
        assertArrayEquals(stereo(32767,-32768), frame);
    }
    @Test public void adaptiveCanStartLower() {
        VideoMode.Rate rate = new VideoMode.Rate(2);
        assertEquals(2,rate.sample(5000,0));
        rate.sample(6000,800);
        rate.sample(6030,830);
        assertEquals(1,rate.sample(6060,860));
    }
}
