package local.tablet.companion;

import static org.junit.Assert.*;
import org.junit.Test;
import java.io.ByteArrayOutputStream;

public class QualityPcmTest {
    static final class Fake implements ListeningPcm.Output {
        int flushes;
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
        assertEquals(1, device.flushes);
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
}
