package local.tablet.companion;

import static org.junit.Assert.*;
import org.junit.Test;
import java.io.ByteArrayOutputStream;

public class QualityPcmTest {
    static final class Fake implements QualityPcm.Output {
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
            for (int j=0;j<20;j++) player.play(block, i*1100 + j*3);
        }
        assertEquals(5,out.pauses);
        assertEquals(6,out.starts);
        assertEquals(2304,out.target);
        for (int i=1;i<=4;i++) player.play(block, 6000 + i*20100);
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
}
