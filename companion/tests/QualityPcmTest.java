package local.tablet.companion;

import static org.junit.Assert.*;
import org.junit.Test;
import java.io.ByteArrayOutputStream;

public class QualityPcmTest {
    static final class Fake implements QualityPcm.Output {
        int capacity = Integer.MAX_VALUE, starts, underruns, hz = 48000;
        final ByteArrayOutputStream output = new ByteArrayOutputStream();
        public int write(byte[] pcm, int offset, int bytes) {
            int n = Math.min(capacity, bytes);
            output.write(pcm, offset, n);
            return n;
        }
        public void start() { starts++; }
        public int underruns() { return underruns; }
        public boolean rate(int rate) { hz = rate; return true; }
    }

    private static final byte[] BLOCK = new byte[LivePcm.BLOCK_BYTES];
    private static PcmQueue incoming() { return new PcmQueue(QualityPcm.CAPACITY, BLOCK.length); }
    private static void offer(PcmQueue queue, int count) {
        for (int i = 0; i < count; i++) queue.offer(BLOCK, BLOCK.length);
    }

    @Test public void adaptiveRatesRequireRepeatedReadStallsAndRecoverInSteps() {
        for (int current : new int[]{192000, 128000}) {
            AdaptiveOpus policy = new AdaptiveOpus();
            for (int i = 1; i <= 22; i++)
                assertEquals(current, policy.sample(2000, true, 300, current, 192000));
            assertEquals(current == 192000 ? 128000 : 96000,
                    policy.sample(2000, true, 300, current, 192000));
        }
        AdaptiveOpus policy = new AdaptiveOpus();
        for (int i = 0; i < 50; i++)
            assertEquals(192000, policy.sample(2000, true, 20, 192000, 192000));
        for (int i = 1; i < 300; i++)
            assertEquals(96000, policy.sample(2000, false, 40, 96000, 192000));
        assertEquals(128000, policy.sample(2000, false, 40, 96000, 192000));
        assertEquals(128000, policy.sample(2000, false, 40, 128000, 128000));
        assertEquals(128000, AdaptiveOpus.limit(192000, 128000));
        assertEquals(96000, AdaptiveOpus.limit(96000, 128000));
    }

    @Test public void fixedOpusChoicesAndInvalidFallback() {
        assertEquals(0, AdaptiveOpus.fixed(0));
        assertEquals(96000, AdaptiveOpus.fixed(1));
        assertEquals(128000, AdaptiveOpus.fixed(2));
        assertEquals(192000, AdaptiveOpus.fixed(3));
        assertEquals(0, AdaptiveOpus.fixed(-1));
        assertEquals(0, AdaptiveOpus.fixed(4));
    }

    @Test public void slowReadsRestartTheUpgradeTimer() {
        AdaptiveOpus policy = new AdaptiveOpus();
        for (int i = 0; i < 300; i++)
            assertEquals(128000, policy.sample(2000, false, 50, 128000, 192000));
        assertEquals(128000, policy.sample(2000, false, 150, 128000, 192000));
        for (int i = 0; i < 299; i++)
            assertEquals(128000, policy.sample(2000, false, 50, 128000, 192000));
        assertEquals(192000, policy.sample(2000, false, 50, 128000, 192000));
    }

    @Test public void adaptiveExtendsReserveOnlyAfterRepeatedStarvation() throws Exception {
        PcmQueue q = incoming();
        offer(q, 350);
        Fake out = new Fake();
        QualityPcm player = new QualityPcm(out, QualityPcm.Mode.ADAPTIVE, 0, true);
        player.pump(q, 0, 0, 0, false);
        out.underruns++;
        player.pump(q, 100, 641, 0, false);
        assertEquals(250, player.targetMs());
        for (int i = 1; i <= 15; i++) player.pump(q, 100+i, 0, 0, false);
        out.underruns++;
        player.pump(q, 5000, 641, 0, false);
        assertEquals(650, player.targetMs());
        for (int i = 1; i <= 15; i++) player.pump(q, 5000+i, 0, 0, false);
        player.pump(q, 15100, 100, 0, false);
        assertEquals(610, player.targetMs());
        assertEquals(0, q.droppedFrames());
    }

    @Test public void backlogPreservesAudioUntilManualReset() throws Exception {
        for (QualityPcm.Mode mode : QualityPcm.Mode.values()) {
            Fake out = new Fake();
            QualityPcm player = new QualityPcm(out, mode, 0);
            PcmQueue q = incoming();
            offer(q, 350);
            for (int i = 0; i < 250; i++) {
                player.pump(q, i*3, 0, 0, false);
                if (i < 160) assertEquals(0, q.droppedFrames());
                offer(q, 1);
            }
            assertEquals(350, q.depth());
            assertEquals(0, q.droppedFrames()); q.reset(); assertEquals(0, q.depth());
            assertEquals(1, out.starts);
        }
    }

    @Test public void directAdbLateUnderrunKeepsFeedingRecoveredBurst() throws Exception {
        PcmQueue q = incoming();
        offer(q, 60);
        for (QualityPcm.Mode mode : new QualityPcm.Mode[]{QualityPcm.Mode.LOW, QualityPcm.Mode.QUALITY}) {
            Fake out = new Fake();
            QualityPcm player = new QualityPcm(out, mode, 0, true);
            player.pump(q, 0, 0, 0, false);
            out.underruns++;
            player.pump(q, 100, 230, 0, false);
            assertFalse(player.priming());
            assertEquals(0, player.refills());
            assertEquals(2 * BLOCK.length, out.output.size());
            assertEquals(mode == QualityPcm.Mode.LOW ? 80 : 242, player.targetMs());
        }
        assertEquals(56, q.depth());
        assertEquals(0, q.droppedFrames());
    }

    @Test public void directRecoveryWaitsForTenStableSecondsAndPreservesAudio() throws Exception {
        PcmQueue q = incoming();
        offer(q, 120);
        Fake out = new Fake();
        QualityPcm player = new QualityPcm(out, QualityPcm.Mode.QUALITY, 0, true);
        player.pump(q, 0, 0, 0, false);
        out.underruns++;
        player.pump(q, 100, 200, 0, false);
        assertEquals(212, player.targetMs());
        for (int i = 1; i <= 10; i++) player.pump(q, 100 + 3*i, 0, 0, false);
        player.pump(q, 10100, 115, 0, false);
        player.pump(q, 20099, 0, 0, false);
        assertEquals(212, player.targetMs());
        player.pump(q, 20100, 0, 0, false);
        assertEquals(204, player.targetMs());
        for (int i = 1; i <= 24; i++) player.pump(q, 20100 + i*10000, 0, 0, false);
        assertEquals(60, player.targetMs());
        assertEquals(120, q.depth() + out.output.size() / BLOCK.length);
        assertEquals(0, q.droppedFrames());
    }

    @Test public void diagnosticsSeparateWindowsAndHandleHeadWrap() {
        AudioTiming timing = new AudioTiming();
        timing.read(0);
        timing.read(600);
        assertEquals("1 gap >25 ms · max 600 ms", timing.window());
        timing.read(620);
        assertEquals("0 gaps >25 ms · max 20 ms", timing.window());
        assertEquals("1 gap >25 ms · max 600 ms", timing.summary());
        assertEquals("1:01:01", AudioTiming.duration(3661999));
        assertEquals(10, AudioTiming.pendingMs((1L << 32) + 580, 100, 1152));
        assertEquals(24, AudioTiming.pendingMs(2000, 0, 1152));
        assertEquals(0, AudioTiming.pendingMs(10, 20, 1152));
    }

    @Test public void overflowCountsEvictedQuietBlocksAndIgnoresPauseOrSyncClears() {
        PcmQueue q = new PcmQueue(1, BLOCK.length);
        q.offer(BLOCK, BLOCK.length, true);
        q.offer(BLOCK, BLOCK.length, false);
        assertEquals(128, q.quietDroppedFrames());
        q.offer(BLOCK, BLOCK.length, true);
        q.clear();
        assertEquals(256, q.droppedFrames());
        assertEquals(128, q.quietDroppedFrames());
        q.reset();
        assertEquals(0, q.quietDroppedFrames());
    }

    @Test public void primesThenAdjustsOnStarvation() throws Exception {
        for (QualityPcm.Mode mode : QualityPcm.Mode.values()) {
            Fake out = new Fake();
            QualityPcm player = new QualityPcm(out, mode, 0);
            PcmQueue queue = incoming();
            offer(queue, (mode.minMs * 48 + 127) / 128 - 1);
            player.pump(queue, 0, 0, 0, false);
            assertEquals(0, out.starts);
            offer(queue, 1);
            player.pump(queue, 5, 0, 0, false);
            assertEquals(1, out.starts);
            queue.clear();
            out.underruns++;
            player.pump(queue, 500, 204, 0, false);
            assertTrue(player.priming());
            assertEquals(Math.min(mode.maxMs, Math.max(mode.minMs + 16, 216)), player.targetMs());
            offer(queue, 300);
            player.pump(queue, 1000, 0, 0, false);
            assertFalse(player.priming());
            int previous = player.targetMs();
            player.pump(queue, 21000, 0, 0, false);
            assertEquals(Math.max(mode.minMs, previous - 8), player.targetMs());
            assertEquals(1, player.refills());
            assertEquals(1, out.starts);
        }
    }

    @Test public void pacedWritesSurviveBurstsAndPartialWrites() throws Exception {
        Fake device = new Fake();
        QualityPcm player = new QualityPcm(device, QualityPcm.Mode.QUALITY, 0);
        PcmQueue q = incoming();
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (int i = 0; i < 250; i++) {
            for (int b = 0; b < block.length; b++) block[b] = (byte)(i + b);
            expected.write(block);
            q.offer(block, block.length);
        }
        for (int i = 0; i < 250; i++) {
            device.capacity = 0;
            assertFalse(player.pump(q, i*3, 0, 0, false));
            device.capacity = 64;
            for (int part = 0; part < 8; part++)
                assertTrue(player.pump(q, i*3+1, 0, 0, false));
        }
        assertEquals(0, q.droppedFrames());
        assertArrayEquals(expected.toByteArray(), device.output.toByteArray());
        offer(q, 4);
        device.capacity = 0;
        assertFalse(player.pump(q, 1000, 0, 0, false));
        assertEquals(3, q.depth());
        try { player.pump(q, 2600, 0, 0, false); fail("Stalled output must be released"); }
        catch (java.io.IOException expectedFailure) { }
    }

    @Test public void lateBurstRetainsFullCapacityAfterWraparound() throws Exception {
        byte[] block = new byte[LivePcm.BLOCK_BYTES];
        PcmQueue q = incoming();
        for (int i = 0; i < QualityPcm.CAPACITY + 113; i++) {
            block[0] = (byte)i;
            q.offer(block, block.length);
        }
        assertEquals(113 * 128, q.droppedFrames());
        assertEquals(750, q.depth());
        for (int i = 113; i < QualityPcm.CAPACITY + 113; i++) {
            assertEquals(block.length, q.take(block));
            assertEquals((byte)i, block[0]);
        }
    }

    // One virtual millisecond per tick, with a separately paced output clock.
    static final class Clock implements QualityPcm.Output {
        int max, queued, underruns, hz = 48000, started, remainder;
        long played;
        boolean empty;
        Clock(QualityPcm.Mode mode) { max = 48 * mode.outputMs; }
        public int write(byte[] pcm, int offset, int bytes) {
            int n = Math.min(bytes / 4, max - queued);
            queued += n;
            if (n > 0) empty = false;
            return n * 4;
        }
        public void start() { started++; }
        public int underruns() { return underruns; }
        public boolean rate(int rate) { hz = rate; return true; }
        public boolean speed(float multiplier) {
            assertTrue(multiplier >= 1f && multiplier <= 1.02f);
            hz = Math.round(multiplier * 48000);
            return true;
        }
        void tick() {
            if (started == 0) return;
            remainder += hz;
            int consume = remainder / 1000;
            remainder %= 1000;
            if (queued < consume && !empty) { underruns++; empty = true; }
            played += Math.min(queued, consume);
            queued = Math.max(0, queued - consume);
        }
    }

    private Clock simulate(QualityPcm.Mode mode, int batch, int drift, int duration) throws Exception {
        Clock out = new Clock(mode);
        PcmQueue q = incoming();
        QualityPcm player = new QualityPcm(out, mode, 0);
        long due = 0;
        byte[] pcm = BLOCK.clone();
        for (int ms = 0; ms < duration; ms++) {
            out.tick();
            if ((long)ms * (48000 + drift) >= due) {
                int blocks = ms < 3000 ? 1 : batch;
                // Include silent PCM during the transition.
                pcm[1] = (byte)(ms >= 2500 && ms < 4000 ? 0 : 99);
                for (int j = 0; j < blocks; j++) q.offer(pcm, pcm.length);
                due += blocks * 128000L;
            }
            int need = player.priming() ? (player.targetMs()*48+127)/128 : 1;
            while (q.depth() >= need) {
                if (!player.pump(q, ms, batch*128/48, 0, false)) break;
                need = player.priming() ? (player.targetMs()*48+127)/128 : 1;
            }
        }
        assertEquals(0, q.droppedFrames());
        assertEquals(1, out.started);
        assertTrue("underruns " + out.underruns, out.underruns <= 2);
        assertTrue("played " + out.played, out.played > (duration - 1100L) * 47);
        return out;
    }

    @Test public void continuousAndBurstySourcesDoNotCauseRepeatedFlushes() throws Exception {
        for (QualityPcm.Mode mode : QualityPcm.Mode.values()) {
            for (int batch : new int[]{1, 30, 56, 57, 60, 75, 96})
                simulate(mode, batch, 0, 20000);
        }
    }

    @Test public void syncGraduallyDrainsHalfSecondWithoutSkipping() throws Exception {
        Clock out = new Clock(QualityPcm.Mode.LOW);
        QualityPcm player = new QualityPcm(out, QualityPcm.Mode.LOW, 0, true);
        player.enableSync();
        PcmQueue q = incoming();
        offer(q, 210);
        int blocks = 210;
        java.util.Set<Integer> speeds = new java.util.HashSet<>();
        for (int ms = 0; ms < 60000; ms++) {
            out.tick();
            if (ms * 48 >= (blocks - 210) * 128) {
                offer(q, 1);
                blocks++;
            }
            while (q.depth() > 0 && player.pump(q, ms, 0, 0, false)) { }
            if (ms < 2000) assertEquals(48000, out.hz);
            speeds.add(player.speedPermille());
        }
        assertEquals(new java.util.HashSet<>(java.util.Arrays.asList(1000,1005,1010,1015,1020)), speeds);
        assertEquals(48000, out.hz);
        assertEquals(0, out.underruns);
        assertEquals(0, q.droppedFrames());
        assertTrue(q.depth() < 22 && q.depth() > 3);
        long inFlight = blocks * 128L - out.played - out.queued - q.depth() * 128L;
        assertTrue(inFlight >= 0 && inFlight <= 128);
    }

    @Test public void recurringGapsAllowRecoveryAfterLargeStall() throws Exception {
        Clock out = new Clock(QualityPcm.Mode.QUALITY);
        QualityPcm player = new QualityPcm(out, QualityPcm.Mode.QUALITY, 0, true);
        player.enableSync();
        PcmQueue q = incoming();
        offer(q, 450);
        int delivered = 0;
        int gap = 0;
        for (int ms = 0; ms <= 13100; ms++) {
            out.tick();
            if (ms == 100 || (ms > 100 && (ms - 100) % 322 == 0)) {
                gap = ms == 100 ? 1464 : 322;
                int due = ms * 48 / 128;
                offer(q, due - delivered);
                delivered = due;
            }
            while (q.depth() > 0 && player.pump(q, ms, gap, 0, false)) { }
            if (ms < 10100) assertEquals(1000, player.speedPermille());
        }
        assertEquals(1020, player.speedPermille());
        for (int ms = 13101; ms < 13110; ms++) {
            out.tick();
            player.pump(q, ms, 1464, 0, false);
        }
        assertEquals(1000, player.speedPermille());
    }

    @Test public void syncPausesOnGapAndProtectsRecentReserve() throws Exception {
        Clock out = new Clock(QualityPcm.Mode.LOW);
        QualityPcm player = new QualityPcm(out, QualityPcm.Mode.LOW, 0, true);
        player.enableSync();
        PcmQueue q = incoming();
        offer(q, 180);
        player.pump(q, 0, 0, 0, false);
        player.pump(q, 2100, 0, 0, false);
        assertEquals(1020, player.speedPermille());
        player.pump(q, 2110, 470, 0, false);
        assertEquals(1000, player.speedPermille());
        player.pump(q, 5000, 0, 0, false);
        assertEquals(1000, player.speedPermille());
        player.pump(q, 12000, 0, 0, false);
        player.pump(q, 14500, 0, 0, false);
        assertEquals(1020, player.speedPermille());
        out.underruns++;
        player.pump(q, 14510, 0, 0, false);
        assertEquals(1000, player.speedPermille());
    }

    @Test public void recoveryIgnoresPauseAndContinuousSilence() {
        AudioRecovery watcher = new AudioRecovery();
        assertTrue(AudioRecovery.canRetry(0));
        assertTrue(AudioRecovery.canRetry(1));
        assertFalse(AudioRecovery.canRetry(2));
        watcher.resume(100);
        assertFalse(watcher.stalled(8099, 0, false));
        assertTrue(watcher.stalled(8100, 0, false));
        assertFalse(watcher.stalled(20000, 0, true));
        watcher.resume(21000);
        assertFalse(watcher.stalled(28000, 0, false));
        for (long now = 29000; now <= 59000; now += 1000) {
            assertFalse(watcher.stalled(now, now - 20, false));
            assertEquals(now == 59000, watcher.recovered(now));
        }
        assertTrue(watcher.stalled(67000, 58980, false));
        assertFalse(watcher.recovered(67000));
    }

    @Test public void startupRequiresTwoStableSamplesAndExcessInBoth() {
        AudioRecovery.Startup check = new AudioRecovery.Startup();
        assertEquals(AudioRecovery.Startup.Decision.WAIT, check.sample(2000,96000,96000,350,false));
        assertEquals(AudioRecovery.Startup.Decision.WAIT, check.sample(2000,96000,96000,350,true));
        assertEquals(AudioRecovery.Startup.Decision.WAIT, check.sample(2000,1000,96000,350,false));
        assertEquals(AudioRecovery.Startup.Decision.WAIT, check.sample(2000,96000,96000,350,false));
        assertEquals(AudioRecovery.Startup.Decision.SYNC, check.sample(2000,96000,96000,120,false));
        check = new AudioRecovery.Startup();
        assertEquals(AudioRecovery.Startup.Decision.WAIT, check.sample(2000,96000,96000,20,false));
        assertEquals(AudioRecovery.Startup.Decision.KEEP, check.sample(2000,96000,96000,300,false));
    }

    @Test public void softwareSyncAlignsStereoPeriodsAndHonorsPartialWrites() throws Exception {
        Fake out = new Fake();
        out.capacity = 124;
        QualityPcm player = new QualityPcm(out, QualityPcm.Mode.LOW, 0, true);
        player.enableSync();
        PcmQueue q = incoming();
        byte[] data = BLOCK.clone();
        int submitted = 0;
        // A 480 Hz tone with opposite stereo phases. Matching periods should
        // produce the original waveform, even across a shortened window.
        for (int tick = 0; tick < 20000; tick++) {
            while (q.depth() < 200) {
                for (int i = 0; i < data.length; i += 4) {
                    int v = (submitted++ % 100 - 50) * 500;
                    data[i] = (byte)v;
                    data[i+1] = (byte)(v >> 8);
                    data[i+2] = (byte)-v;
                    data[i+3] = (byte)(-v >> 8);
                }
                q.offer(data, data.length);
            }
            player.pump(q, tick, 0, 0, false);
        }
        assertTrue(player.softwareSync());
        assertEquals(1020, player.speedPermille());
        assertEquals(0, q.droppedFrames());
        byte[] rendered = out.output.toByteArray();
        int consumed = submitted - q.depth() * 128;
        double ratio = consumed * 4.0 / rendered.length;
        assertTrue("tempo " + ratio, ratio > 1.015 && ratio < 1.022);
        for (int i = 0; i < rendered.length; i += 4) {
            int v = (i / 4 % 100 - 50) * 500;
            assertEquals(v, (rendered[i] & 255) | (rendered[i+1] << 8));
            assertEquals(-v, (rendered[i+2] & 255) | (rendered[i+3] << 8));
        }
    }

    @Test public void unsupportedSpeedLeavesOutputRunning() throws Exception {
        Fake out = new Fake();
        QualityPcm player = new QualityPcm(out, QualityPcm.Mode.QUALITY, 0);
        player.enableSync();
        PcmQueue q = incoming();
        offer(q, 200);
        for (int i = 0; i < 10; i++) player.pump(q, i*500, 0, 0, false);
        assertTrue(player.softwareSync());
        assertEquals(1020, player.speedPermille());
        assertEquals(10 * BLOCK.length, out.output.size());
    }

    @Test public void compensatesBothClockDirectionsWithinLimits() throws Exception {
        Clock faster = simulate(QualityPcm.Mode.QUALITY, 1, 48, 120000);
        Clock slower = simulate(QualityPcm.Mode.QUALITY, 1, -48, 120000);
        assertTrue(faster.hz > 48000 && faster.hz <= 48144);
        assertTrue(slower.hz < 48000 && slower.hz >= 47856);
    }

    @Test public void missingDataRefillsOnceWhileSilentPcmKeepsPlaying() throws Exception {
        PcmQueue q = incoming();
        Fake out = new Fake();
        QualityPcm player = new QualityPcm(out, QualityPcm.Mode.QUALITY, 0);
        offer(q, 200);
        for (int i=0; i<200; i++) player.pump(q, i*3, 0, 0, false);
        assertEquals(0, player.refills());
        assertEquals(200 * BLOCK.length, out.output.size());
        out.underruns++;
        player.pump(q, 700, 0, 0, false);
        assertTrue(player.priming());
        offer(q, 100);
        for (int i=0; i<30; i++) {
            if (i < 6) out.underruns++;
            player.pump(q, 1000+i*3, 400, 0, false);
        }
        assertEquals(1, player.refills());
        assertEquals(230 * BLOCK.length, out.output.size());
        q.close();
        try { player.pump(q, 1400, 0, 0, false); fail("Disconnect must close the player"); }
        catch (java.io.EOFException ended) { }
    }

    @Test public void repeatedSwitchesReprimeWithoutStaleSamples() throws Exception {
        PcmQueue queue = incoming();
        for (int i = 0; i < 50; i++) {
            QualityPcm.Mode mode = QualityPcm.Mode.values()[i % 4];
            Fake device = new Fake();
            QualityPcm player = new QualityPcm(device, mode, 0);
            queue.clear();
            byte[] data = BLOCK.clone();
            data[0] = (byte)i;
            queue.offer(data, data.length);
            offer(queue, 210);
            player.pump(queue, 0, 0, 0, false);
            assertEquals(1, device.starts);
            assertArrayEquals(data, device.output.toByteArray());
        }
    }

    @Test public void stereoDefaultAndNoOverflowOnMono() {
        ListeningPcm player = new ListeningPcm();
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
        ListeningPcm player = new ListeningPcm();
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
            long end = AudioPair.expiryAt(100L, minutes);
            assertTrue(AudioPair.valid(100,end,end-1));
            assertFalse(AudioPair.valid(100,end,end));
            assertFalse(AudioPair.valid(100,end,99));
        }
        assertTrue(AudioPair.valid(100,Long.MAX_VALUE,120));
        assertFalse(AudioPair.valid(100,Long.MAX_VALUE-1,120));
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
        assertEquals(76,dst[0]);
        slow.close();
        assertEquals(-1,slow.take(dst));
        fast.offer(source, 12);
        assertEquals(12,fast.take(dst));
    }

    @Test public void sustainedUnderrunsGrowDirectQualityWithinLimit() throws Exception {
        for (QualityPcm.Mode mode : QualityPcm.Mode.values()) {
            Fake out = new Fake();
            QualityPcm player = new QualityPcm(out, mode, 0);
            PcmQueue q = incoming();
            offer(q, 320);
            for (int i = 0; i < 32; i++) {
                for (int j = 0; j < 20; j++) player.pump(q, 1000*i+j, 220, 0, false);
                offer(q, 20);
                out.underruns++;
            }
            assertEquals(mode.maxMs, player.targetMs());
        }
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
        assertEquals(32768,CapturePcm.Mode.STANDARD.bufferBytes(1024));
        assertEquals(96000,CapturePcm.Mode.CINEMA.bufferBytes(1024));
        assertEquals(131072,CapturePcm.Mode.CINEMA.bufferBytes(131072));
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
        assertEquals(0,queue.poll(block,56));
        queue.offer(block,512);
        assertEquals(512,queue.poll(block,56));
        for (int i=0;i<60;i++) queue.offer(block,512);
        assertEquals(3*128,queue.droppedFrames());
        queue.clear();
        assertEquals(0,queue.depth());
        queue.close();
        assertEquals(-1,queue.poll(block,1));
    }
}
