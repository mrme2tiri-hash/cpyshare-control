package local.tablet.companion;

import static org.junit.Assert.*;
import java.io.*;
import java.util.*;
import org.junit.Test;

public class RemoteVolumeTest {
    @Test public void mediaUsesTheFullRemoteRange() throws Exception {
        List<String> commands = new ArrayList<>();
        int[] level = RemoteVolume.change(cmd -> {
            commands.add(cmd);
            return RemoteVolume.read(new BufferedReader(new StringReader(
                    "calling AudioManager.setStreamVolume(3, 105, 0)\n[v] volume is 105 in range [0..160]\nDONE\n")));
        }, 3, 105, 56);
        assertArrayEquals(new int[]{105,0,160}, level);
        assertEquals(1, commands.size());
        assertTrue(commands.get(0).startsWith("cmd audio set-volume 3 105 "));
        assertTrue(commands.get(0).endsWith("cmd media_session volume --stream 3 --get"));
    }

    @Test public void unchangedUsesOneCompatibilityAttempt() throws Exception {
        List<String> commands = new ArrayList<>();
        int[] result = RemoteVolume.change(cmd -> {
            commands.add(cmd);
            return new int[]{commands.size() == 1 ? 12 : 7, 0, 16};
        }, 4, 7, 12);
        assertEquals(7, result[0]);
        assertEquals(2, commands.size());
        assertTrue(commands.get(1).startsWith("cmd media_session volume --stream 4 --set 7 "));
    }

    @Test public void keepDeviceLimitsAndRejectBadReplies() throws Exception {
        List<String> commands = new ArrayList<>();
        assertEquals(8, RemoteVolume.change(cmd -> {
            commands.add(cmd);
            return new int[]{8,0,16};
        }, 2, 10, 0)[0]);
        assertEquals(1, commands.size());
        assertNull(RemoteVolume.read(new BufferedReader(new StringReader(
                "volume is 100 in range [0..16]\nDONE\n"))));
    }

    @Test public void openingMixerNeverWrites() throws Exception {
        RemoteVolume.change(cmd -> {
            assertEquals("cmd media_session volume --stream 2 --get", cmd);
            return new int[]{0,0,16};
        }, 2, -1, -1);
    }
}
