package local.tablet.companion;

import static local.tablet.companion.VideoMode.Backlog.Action.*;
import static org.junit.Assert.*;
import java.io.*;
import java.net.SocketTimeoutException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.Test;

public class VideoRecoveryTest {
    @Test public void verifiedReplyCanRetryThenSucceed() throws Exception {
        byte[] response = {'C','N','X','N'};
        for (int i = 0; i < 4; i++) {
            try {
                WirelessAdb.readReply(new ByteArrayInputStream(response, 0, i), true);
                fail();
            } catch (WirelessAdb.InterruptedReply e) {
                assertTrue(DirectVideo.retryNegotiation(e, true, 0));
                assertTrue(DirectVideo.retryNegotiation(e, true, 1));
                assertFalse(DirectVideo.retryNegotiation(e, true, 2));
                assertFalse(DirectVideo.retryNegotiation(e, false, 0));
                assertFalse(DirectVideo.retry(e, 0, true));
            }
        }
        assertArrayEquals(response, WirelessAdb.readReply(new ByteArrayInputStream(response), true));
    }

    @Test public void explicitRejectionAndUnverifiedPeerStayTerminal() throws Exception {
        try {
            WirelessAdb.readReply(new ByteArrayInputStream(new byte[0]), false);
            fail();
        } catch (EOFException expected) {}
        try {
            WirelessAdb.readReply(new ByteArrayInputStream(new byte[]{'A','U','T','H'}), true);
            fail();
        } catch (IOException e) {
            assertFalse(DirectVideo.retryNegotiation(e, true, 0));
            assertFalse(DirectVideo.retry(e, 0, true));
        }
        SSLHandshakeException reset = new SSLHandshakeException("connection reset");
        assertTrue(DirectVideo.retryNegotiation(reset, true, 0));
        reset.initCause(new WirelessAdb.ChangedKey());
        assertFalse(DirectVideo.retryNegotiation(reset, true, 0));
        assertFalse(DirectVideo.retryNegotiation(new SocketTimeoutException(), true, 0));
    }

    @Test public void skipOnlyUntilKeyframeOrNewSession() {
        VideoMode.Backlog b = new VideoMode.Backlog();
        assertEquals(PLAY, b.sample(0, 0, true));
        assertEquals(PLAY, b.sample(60000, 30, false));
        assertEquals(PLAY, b.sample(61000, 1454, false));
        assertEquals(PLAY, b.sample(61030, 1100, false));
        assertEquals(RESET, b.sample(61060, 990, false));
        assertEquals(SKIP, b.sample(61090, 300, false));
        assertEquals(PLAY, b.sample(61120, 200, true));
        for (int i = 1; i <= 3; i++) assertEquals(PLAY, b.sample(62000+i, 999, false));
        assertEquals(RESET, b.sample(73000, 999, false));
        b.newSession();
        assertEquals(PLAY, b.sample(74000, 0, false));
    }

    @Test public void severeBacklogReconnectIsBoundedAcrossSessions() {
        VideoMode.Backlog b = new VideoMode.Backlog();
        assertEquals(PLAY, b.sample(1, 2600, false));
        assertEquals(RECONNECT, b.sample(2, 2700, false));
        b.newSession();
        assertEquals(PLAY, b.sample(5000, 10293, false));
        assertEquals(RECONNECT, b.sample(31000, 20908, false));
        b.newSession();
        assertEquals(PLAY, b.sample(65000, 36030, false));
    }

    @Test public void onlyKnownHelperDiagnosticsReachLogs() {
        for (String line : new String[]{"RTC_ERROR bind permission", "RTC_EXIT 126"})
            assertEquals(line, RtcVideo.diagnostic(line));
        for (String line : new String[]{"RTC_ERROR peer secret", "RTC_EXIT 126 secret",
                "a=ice-pwd:secret", "panic: secret", "permission denied: secret"})
            assertFalse(RtcVideo.diagnostic(line).contains("secret"));
    }

    @Test public void onlyDirectTcpRampsPastEightAndStillBacksOff() {
        for (boolean tcp : new boolean[]{true,false}) {
            VideoMode.Rate rate = new VideoMode.Rate(2);
            int ceiling = tcp ? 24 : 8;
            int value = 0;
            for (int t = 0; t <= 62000; t += 40) {
                value = rate.sample(t, t, tcp);
                assertTrue(value <= ceiling);
            }
            assertEquals(ceiling, value);
            for (int t = 62040; t <= 62120; t += 40) value = rate.sample(t, t - 150, tcp);
            assertEquals(ceiling / 2, value);
        }
    }
}
