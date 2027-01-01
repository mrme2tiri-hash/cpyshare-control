package local.tablet.companion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;
import static org.junit.Assert.*;

public class SenderMixTest {
    private static byte[] pcm(int... values) {
        ByteBuffer b = ByteBuffer.allocate(values.length * 2).order(ByteOrder.LITTLE_ENDIAN);
        for (int v : values) b.putShort((short)v);
        return b.array();
    }
    @Test public void independentLevels() {
        byte[] audio = pcm(8000,-4000,8000,-4000);
        SenderMix.apply(audio,8,pcm(2000,30000),2,50,25);
        assertArrayEquals(pcm(4500,-1500,4000,-2000),audio);
    }
    @Test public void muteEachInput() {
        byte[] audio = pcm(8000,-4000);
        SenderMix.apply(audio,4,pcm(2000),2,100,0);
        assertArrayEquals(pcm(8000,-4000),audio);
        SenderMix.apply(audio,4,pcm(-2000),2,0,100);
        assertArrayEquals(pcm(-2000,-2000),audio);
    }
    @Test public void saturate() {
        byte[] audio = pcm(30000,31000,-30000,-31000);
        SenderMix.apply(audio,8,pcm(20000,-20000),4,100,100);
        assertArrayEquals(pcm(32767,32767,-32768,-32768),audio);
    }
}
