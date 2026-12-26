package local.tablet.companion;

import static org.junit.Assert.*;
import org.junit.Test;
import java.io.ByteArrayOutputStream;

public class QualityPcmTest {
    static final class Fake implements ListeningPcm.Output {
        int flushes, waits, freeAfter;
        public boolean waitForSpace() {
            if (freeAfter == 0) return false;
            if (++waits >= freeAfter) capacity = Integer.MAX_VALUE;
            return true;
        }
        public void flush() { flushes++; }
        int capacity = Integer.MAX_VALUE, starts, pauses, target, underruns;
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        public int write(byte[] pcm, int bytes) {
            int n = Math.min(capacity, bytes);
            output.write(pcm, 0, n);
            return n;
        }
        public void start() { starts++; }
        public void pause() { pauses++; }
        public int underruns() { return underruns; }
        public void setBufferFrames(int frames) { target = frames; }
    }

    @Test public void primesThenAdjustsOnStarvation() throws Exception {
        Fake out = new Fake();
        QualityPcm player = new QualityPcm(out);
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        for (int i=0; i<8; i++) player.play(block, i*3);
        assertEquals(0, out.starts);
        player.play(block,24);
        assertEquals(1, out.starts);
        assertEquals(1152,out.target);
        for (int i=1;i<=5;i++) {
            out.underruns++;
            for (int j=0;j<30;j++) player.play(block, i*1100 + j*3);
        }
        assertEquals(5,out.pauses);
        assertEquals(6,out.starts);
        assertEquals(3072,out.target);
        for (int i=1;i<=6;i++) player.play(block, 6000 + i*20100);
        assertEquals(1152,out.target);
    }

    @Test public void preservesShortBurstsAndBoundsLongStalls() throws Exception {
        Fake out = new Fake();
        QualityPcm player = new QualityPcm(out);
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        out.capacity = 0;
        for (int i=1;i<=8;i++) { block[0]=(byte)i; player.play(block,1); }
        out.capacity = Integer.MAX_VALUE;
        player.play(block,3);
        for(int i=1;i<=8;i++) assertEquals(i, out.output.toByteArray()[(i-1)*block.length]);
        assertEquals(0,player.droppedFrames());
        out.capacity = 0;
        for (int i=0;i<80;i++) player.play(block,i+4);
        assertEquals(71*128,player.droppedFrames());
    }

    @Test public void pacedWritesSurviveBurstsAndPartialWrites() throws Exception {
        Fake device = new Fake();
        QualityPcm player = new QualityPcm(device);
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (int i = 0; i < 500; i++) {
            if (i >= 9) {
                device.capacity = i % 2 == 0 ? 0 : 64;
                device.freeAfter = device.waits + 3;
            }
            for (int b = 0; b < block.length; b++) block[b] = (byte)(i + b);
            expected.write(block);
            player.play(block, 3 * i);
        }
        assertEquals(0, player.droppedFrames());
        assertEquals(491 * 3, device.waits);
        assertArrayEquals(expected.toByteArray(), device.output.toByteArray());
        device.capacity = 0;
        device.freeAfter = Integer.MAX_VALUE;
        player.play(block, 1500);
        assertEquals(491 * 3 + 12, device.waits);
    }

    @Test public void lateBurstKeepsFreshPrimeAfterWraparound() throws Exception {
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        PcmQueue q = new PcmQueue(112, block.length);
        for (int i = 0; i < 56; i++) q.offer(block, block.length);
        assertFalse(q.trimQualityBacklog());
        // About 1.3 seconds of PCM arriving all at once.
        for (int i = 56; i < 488; i++) {
            block[0] = (byte)i;
            q.offer(block, block.length);
        }
        assertTrue(q.trimQualityBacklog());
        assertEquals(479 * 128, q.droppedFrames());
        assertEquals(9, q.depth());
        for (int i = 479; i < 488; i++) {
            assertEquals(block.length, q.take(block));
            assertEquals((byte)i, block[0]);
        }
    }

    @Test public void repeatedSwitchesFlushAndReprime() throws Exception {
        Fake device = new Fake();
        ListeningPcm player = new ListeningPcm(device);
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        for (int i = 0; i < 50; i++) {
            player.play(block, 0, false, 0, false);
            int before = device.starts;
            for (int j = 0; j < 8; j++) player.play(block, j * 3, true, 0, false);
            assertEquals(before, device.starts);
            player.play(block, 24, true, 0, false);
            assertEquals(before + 1, device.starts);
        }
        assertEquals(99, device.flushes);
    }

    @Test public void switchModesOnSameOutput() throws Exception {
        Fake device = new Fake();
        ListeningPcm player = new ListeningPcm(device);
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        player.play(block, 0, false, 0, false);
        assertEquals(384, device.target);
        for (int i=1; i<=9; i++) player.play(block, i*3, true, 0, false);
        assertEquals(1152, device.target);
        assertEquals(2, device.starts);
        player.play(block, 30, false, 0, false);
        assertEquals(2, device.flushes);
        assertEquals(3, device.starts);
        assertEquals(384, device.target);
        assertEquals(11*block.length,device.output.size());
    }

    @Test public void stereoDefaultAndNoOverflowOnMono() {
        ListeningPcm player = new ListeningPcm(new Fake());
        byte[] samples = {0,-128,-1,127, -1,127,-1,127, 0,-128,0,-128};
        byte[] b = samples.clone();
        player.process(b, ListeningPcm.STEREO, false);
        assertArrayEquals(samples, b);
        player.process(b, ListeningPcm.MONO, false);
        assertArrayEquals(new byte[]{0,0,0,0, -1,127,-1,127, 0,-128,0,-128},b);
        byte[] pair = {1,2,3,4};
        player.process(pair, ListeningPcm.LEFT, false);
        assertArrayEquals(new byte[]{1,2,1,2},pair);
        pair = new byte[]{1,2,3,4};
        player.process(pair, ListeningPcm.RIGHT, false);
        assertArrayEquals(new byte[]{3,4,3,4},pair);
    }

    @Test public void repairsIsolatedImpulseAcrossPacketsAndPreservesStep() {
        ListeningPcm player = new ListeningPcm(new Fake());
        byte[] first = new byte[LivePcm.BLOCK_BYTES];
        first[first.length-3] = 100;
        first[first.length-1] = -100;
        player.process(first,0,true);
        byte[] next = new byte[LivePcm.BLOCK_BYTES];
        for (int i=3;i<next.length;i+=4) next[i] = -100;
        player.process(next,0,true);
        assertEquals(1,player.repaired());
        assertEquals(0,next[5]);
        assertEquals(-100,next[7]);
        assertEquals(-100,next[11]);
    }

    @Test public void pairingCodeAndExpiryAreBounded() throws Exception {
        String suffix = "192.168.10.3/45678/" + "a".repeat(64) + "/" + "f".repeat(32);
        for (int minutes : AudioPair.MINUTES) {
            AudioInvite code = new AudioInvite("cpy2/" + minutes + "/" + suffix);
            assertEquals(minutes, code.minutes);
            assertEquals("cpy2 " + minutes + " " + code.secret + "\n",
                    new String(code.request(), java.nio.charset.StandardCharsets.US_ASCII));
            long end = 100L + minutes * 60000L;
            assertTrue(AudioPair.valid(100,end,end-1));
            assertFalse(AudioPair.valid(100,end,end));
            assertFalse(AudioPair.valid(100,end,99));
        }
        assertFalse(AudioPair.valid(100,Long.MAX_VALUE,120));
        for (String invalid : new String[]{"0","61","10081","-60","060"}) {
            try {
                new AudioInvite("cpy2/"+invalid+"/"+suffix);
                fail("Invalid duration accepted");
            } catch (java.io.IOException expected) {}
        }
        assertEquals(0, new AudioInvite("cpy1/"+suffix).minutes);
    }

    @Test public void slowListenerNeverBlocksOtherQueue() throws Exception {
        PcmQueue slow = new PcmQueue(), fast = new PcmQueue();
        byte[] source = new byte[PcmQueue.BYTES], dst = source.clone();
        for (int i=0; i<100; i++) {
            source[0] = (byte)i;
            slow.offer(source, source.length);
            fast.offer(source, 512);
            source[0] = -1;
            assertEquals(512, fast.take(dst));
            assertEquals(i, dst[0]);
        }
        assertEquals(source.length,slow.take(dst));
        assertEquals(88,dst[0]);
        slow.close();
        assertEquals(-1,slow.take(dst));
        fast.offer(source, 12);
        assertEquals(12,fast.take(dst));
    }

    @Test public void sustainedUnderrunsGrowDirectQualityWithinLimit() throws Exception {
        Fake device = new Fake();
        QualityPcm player = new QualityPcm(device);
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        for (int i=0;i<20;i++) {
            device.underruns++;
            for(int j=0;j<50;j++) player.play(block, 1200*i+j*3);
        }
        assertEquals(5760,device.target);
        assertEquals(2304,LivePcm.MAX_FRAMES);
    }

    @Test public void captureDefaultsAreBitExactAndCinemaReservesMoreSpace() {
        assertEquals(CapturePcm.Mode.STANDARD, CapturePcm.Mode.from("unknown"));
        for (CapturePcm.Mode mode : new CapturePcm.Mode[]{CapturePcm.Mode.STANDARD, CapturePcm.Mode.CINEMA}) {
            CapturePcm pcm = new CapturePcm(mode);
            new java.util.Random(1).nextBytes(pcm.input);
            byte[] original = pcm.input.clone();
            assertEquals(1024, pcm.convert(1024));
            assertArrayEquals(original, pcm.output);
        }
        assertEquals(16384,CapturePcm.Mode.STANDARD.bufferBytes(1024));
        assertEquals(48000,CapturePcm.Mode.CINEMA.bufferBytes(1024));
        assertEquals(65536,CapturePcm.Mode.CINEMA.bufferBytes(65536));
    }

    @Test public void captureMonoCopiesSignedSamplesAndChecksFrameAlignment() {
        CapturePcm pcm = new CapturePcm(CapturePcm.Mode.MONO);
        pcm.input[0]=0; pcm.input[1]=-128;
        pcm.input[2]=-1; pcm.input[3]=127;
        assertEquals(8,pcm.convert(4));
        assertArrayEquals(new byte[]{0,-128,0,-128,-1,127,-1,127},
                java.util.Arrays.copyOf(pcm.output,8));
        assertEquals(1,pcm.jumpsL);
        assertEquals(0,pcm.jumpsR);
        try { pcm.convert(3); fail("Unaligned capture accepted"); }
        catch (IllegalArgumentException expected) {}
    }

    @Test public void compatibilityPreservesClockAndChannelSeparation() {
        CapturePcm pcm = new CapturePcm(CapturePcm.Mode.COMPATIBILITY);
        int frames = 0, sent = 0;
        while (frames < 44100) {
            int n = Math.min(44100-frames, frames%2 == 0 ? 235 : 79);
            for (int i=0;i<n;i++) {
                pcm.input[4*i+1] = 32;
                pcm.input[4*i+3] = -64;
            }
            int bytes = pcm.convert(n*4);
            assertTrue(bytes <= PcmQueue.BYTES);
            for (int i=0;i<bytes;i+=4) {
                assertEquals(32,pcm.output[i+1]);
                assertEquals(-64,pcm.output[i+3]);
            }
            sent += bytes/4;
            frames += n;
        }
        assertEquals(48000,sent);
        assertEquals(0,pcm.jumpsR);
    }

    @Test public void diagnosticBoundariesAndCinemaPriming() throws Exception {
        AudioTiming timing = new AudioTiming();
        timing.read(0); timing.read(25); timing.read(51);
        assertEquals(1,timing.gaps);
        assertEquals(26,timing.peak);
        CapturePcm pcm = new CapturePcm(CapturePcm.Mode.STANDARD);
        pcm.input[3]=-128;
        pcm.convert(4);
        pcm.input[3]=127;
        pcm.convert(4);
        assertEquals(1,pcm.jumpsR);
        assertEquals(0,pcm.jumpsL);
        PcmQueue queue = new PcmQueue(112,512);
        byte[] block = new byte[512];
        for (int i=0;i<55;i++) queue.offer(block,512);
        assertEquals(0,queue.poll(block,PcmQueue.CINEMA_PRIME));
        queue.offer(block,512);
        assertEquals(512,queue.poll(block,PcmQueue.CINEMA_PRIME));
        for (int i=0;i<60;i++) queue.offer(block,512);
        assertEquals(3*128,queue.droppedFrames());
        queue.clear();
        assertEquals(0,queue.depth());
        queue.close();
        assertEquals(-1,queue.poll(block,1));
    }
}
