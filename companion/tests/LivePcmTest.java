package local.tablet.companion;

import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import org.junit.Test;

public class LivePcmTest {
    private static final class Device implements LivePcm.Output {
        final ByteArrayOutputStream heard = new ByteArrayOutputStream();
        int writable = Integer.MAX_VALUE;
        int underruns, frames;

        public int write(byte[] pcm, int bytes) {
            int n = Math.min(bytes, writable);
            if (n > 0) heard.write(pcm, 0, n);
            return n;
        }
        public int underruns() { return underruns; }
        public void setBufferFrames(int frames) { this.frames = frames; }
    }

    private static byte[] block(int value) {
        byte[] pcm = new byte[LivePcm.BLOCK_BYTES];
        Arrays.fill(pcm, (byte)value);
        return pcm;
    }

    @Test public void pauseDropsUnplayedBytesEvenOnQuickResume() throws Exception {
        Device device = new Device();
        LivePcm live = new LivePcm(device, 192);
        device.writable = 0;
        live.play(block(1), 0);
        live.discardPending();
        device.writable = Integer.MAX_VALUE;
        live.play(block(2), 4);
        assertArrayEquals(block(2), device.heard.toByteArray());
    }

    @Test public void stableUsbWritesImmediatelyAndKeepsPartialWritesInOrder() throws Exception {
        Device device = new Device();
        LivePcm live = new LivePcm(device, 192);
        assertEquals(384, device.frames);
        device.writable = 64 * LivePcm.FRAME_BYTES;
        live.play(block(1), 0);
        assertEquals(device.writable, device.heard.size());
        device.writable = Integer.MAX_VALUE;
        live.play(block(2), 3);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        expected.write(block(1));
        expected.write(block(2));
        assertArrayEquals(expected.toByteArray(), device.heard.toByteArray());
    }

    @Test public void aStallCannotBuildAnUnboundedQueue() throws Exception {
        Device device = new Device();
        LivePcm live = new LivePcm(device, 240);
        device.writable = 0;
        for (int i = 0; i < 80; i++) live.play(block(i), i * 3);
        device.writable = Integer.MAX_VALUE;
        live.play(block(80), 240);
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (int i = 78; i <= 80; i++) expected.write(block(i));
        assertArrayEquals(expected.toByteArray(), device.heard.toByteArray());
    }

    @Test public void aPauseClearsOldSamplesAndIgnoresIdleUnderruns() throws Exception {
        Device device = new Device();
        LivePcm live = new LivePcm(device, 0);
        device.writable = 0;
        live.play(block(1), 0);
        device.writable = Integer.MAX_VALUE;
        device.underruns++;
        live.play(block(2), 5000);
        assertArrayEquals(block(2), device.heard.toByteArray());
        assertEquals(384, device.frames);
    }

    @Test public void jitterGrowsTheBufferAndStablePlaybackShrinksIt() throws Exception {
        Device device = new Device();
        LivePcm live = new LivePcm(device, 192);
        byte[] block = block(0);
        for (int t = 0; t <= 1000; t += 4) {
            if (t == 500) device.underruns++;
            live.play(block, t);
        }
        assertEquals(384, device.frames);
        device.underruns++;
        for (int t = 1004; t <= 2000; t += 4) live.play(block, t);
        assertEquals(576, device.frames);
        for (int t = 2004; t <= 22000; t += 4) live.play(block, t);
        assertEquals(384, device.frames);
        for (int t = 22004; t <= 35000; t += 4) {
            if (t % 1000 == 0) device.underruns++;
            live.play(block, t);
        }
        assertEquals(LivePcm.MAX_FRAMES, device.frames);
    }

    @Test public void rejectsBrokenTrackAndMisalignedWrites() {
        Device device = new Device();
        LivePcm live = new LivePcm(device, 192);
        for (int bad : new int[]{-6, 3}) {
            device.writable = bad;
            assertThrows(IOException.class, () -> live.play(block(1), 0));
        }
    }
}
