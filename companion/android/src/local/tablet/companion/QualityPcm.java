package local.tablet.companion;

import java.io.IOException;

/** One Direct Audio receiver. The independent socket reader never waits for the sound device. */
final class QualityPcm {
    enum Mode {
        LOW("Low latency", 20, 80, 16),
        QUALITY("Quality", 60, 250, 24),
        CINEMA("Cinema", 150, 150, 24),
        ADAPTIVE("Adaptive", 60, 650, 24);

        final String label;
        final int minMs, maxMs, outputMs;
        Mode(String label, int min, int max, int output) {
            this.label = label;
            minMs = min;
            maxMs = max;
            outputMs = output;
        }
    }

    interface Output {
        int write(byte[] pcm, int offset, int bytes);
        int underruns();
        void start();
        boolean rate(int hz);
        default boolean speed(float multiplier) { return false; }
    }

    static final int CAPACITY = 750; // Two seconds, including the largest prime and burst margin.
    private static final int FRAMES = LivePcm.BLOCK_BYTES / LivePcm.FRAME_BYTES;
    private static final int RATE = LivePcm.RATE;
    private final Output out;
    private final Mode mode;
    private final boolean directAdb;
    private final ListeningPcm filter = new ListeningPcm();
    private final byte[] block = new byte[LivePcm.BLOCK_BYTES];
    private byte[] pending = block;
    private int offset, limit;
    private int target, underruns, low = Integer.MAX_VALUE, high, correction;
    private long stableSince, windowStart, blockedSince = -1;
    private boolean started, priming = true, adjustable = true;
    private int refills, warmup;
    private long lastStarve = -60000;
    private int recentGap;
    private long gapWindow;
    QualityPcm(Output output, Mode mode, long now) {
        this(output, mode, now, false);
    }

    QualityPcm(Output output, Mode mode, long now, boolean directAdb) {
        this.directAdb = directAdb;
        this.mode = mode;
        out = output;
        target = mode.minMs;
        underruns = out.underruns();
        stableSince = windowStart = now;
    }

    int targetMs() { return target; }
    int refills() { return refills; }
    int correctionHz() { return correction; }
    long repaired() { return filter.repaired(); }
    boolean priming() { return priming; }

    // A separate controller per output. Never combine pitch-preserving speed
    // with setPlaybackRate, which changes both tempo and pitch.
    private boolean sync;
    private StereoTempo tempo;
    private int extraPermille, reserveMs;
    private long reserveUntil;
    void enableSync() { sync = true; }
    boolean softwareSync() { return tempo != null; }
    int speedPermille() { return 1000 + extraPermille; }

    private void speed(int extra) throws IOException {
        if (extra == extraPermille) return;
        if (tempo == null && !out.speed(1f + extra / 1000f)) {
            // Never apply software correction on top of a sped-up output.
            if (extraPermille != 0 && !out.speed(1f))
                throw new IOException("Cannot restore playback speed");
            tempo = new StereoTempo();
        }
        extraPermille = extra;
    }

    private void synchronize(int depth, long now, int gapMs, boolean starved) throws IOException {
        if (now >= reserveUntil) reserveMs = 0;
        // Smaller gaps must not renew a previous long stall indefinitely.
        if (gapMs >= 80 && gapMs >= reserveMs) {
            reserveMs = gapMs;
            reserveUntil = now + 10000;
        }
        int excess = depth * FRAMES / 48 - Math.max(target, reserveMs);
        if (!started || priming || starved || excess < 30) {
            speed(0);
            low = Integer.MAX_VALUE;
            windowStart = now;
            return;
        }
        // Use the minimum over two seconds to ignore isolated packet bursts.
        low = Math.min(low, excess);
        if (now - windowStart < 2000) return;
        speed(low >= 300 ? 20 : low >= 150 ? 15 : low >= 80 ? 10 : 5);
        low = Integer.MAX_VALUE;
        windowStart = now;
    }

    private void adapt(long now, int gapMs, int depth) {
        int count = out.underruns();
        boolean adaptive = mode == Mode.ADAPTIVE;
        if (now - gapWindow >= 3000) {
            recentGap = 0;
            gapWindow = now;
        }
        recentGap = Math.max(recentGap, gapMs);
        if (started && !priming && warmup == 0 && count > underruns) {
            // Let the empty track wait for a reserve. Never flush playable samples
            // merely because a large batch arrived, even after a long read gap.
            boolean repeated = adaptive && now - lastStarve <= 60000;
            int ceiling = adaptive && !repeated ? Math.max(250, target) : mode.maxMs;
            target = Math.min(ceiling, Math.max(target + 16, (repeated ? recentGap : Math.min(gapMs, 1000)) + 12));
            lastStarve = now;
            stableSince = windowStart = now;
            low = Integer.MAX_VALUE;
            high = 0;
            // ADB can deliver a burst before Android reports the preceding
            // underrun. Feed an entire available output buffer immediately.
            priming = !directAdb || depth * FRAMES < mode.outputMs * 48;
            // Some mixers increment the counter while the track is still
            // starting. Give the new reserve time to reach the output.
            warmup = mode.outputMs * 48;
            if (priming) refills++;
        } else if (directAdb && (gapMs >= (adaptive && target > 250 ? target - 40 : 80) || count > underruns || priming || warmup > 0 || depth == 0)) {
            // Keep the reserve while delivery is uneven or the track is refilling.
            stableSince = now;
        } else if (now - stableSince >= (directAdb ? 10000 : 20000) && !priming) {
            target = Math.max(mode.minMs, target - (adaptive && target > 250 ? Math.min(40, target - 250) : 8));
            stableSince = now;
        }
        underruns = count;
    }

    // Only compensate sustained queue drift. Ordinary packet bursts span
    // both sides of the target and must not modulate pitch on every packet.
    private void drift(int depth, long now) {
        int buffered = depth * FRAMES / 48 + mode.outputMs;
        low = Math.min(low, buffered);
        high = Math.max(high, buffered);
        if (now - windowStart < 2000) return;
        int error = low > target + 8 ? low - target - 8
                : high < target - 8 ? high - target + 8 : 0;
        int desired = Math.max(-144, Math.min(144, error * 4)); // ±0.3%
        int next = correction + Math.max(-24, Math.min(24, desired - correction));
        if (adjustable && next != correction) {
            if (out.rate(RATE + next)) correction = next;
            else adjustable = false;
        }
        low = Integer.MAX_VALUE;
        high = 0;
        windowStart = now;
    }

    // A false result means the track is full. Retain the unwritten suffix
    // and let the caller check pause/restart before trying again.
    boolean pump(PcmQueue queue, long now, int gapMs, int channels, boolean clicks)
            throws IOException, InterruptedException {
        if (offset == limit) {
            // The original Cinema path kept feeding a nonempty output queue.
            // A delayed underrun report alone should not start another refill.
            int depth = queue.depth();
            int previous = underruns;
            if (mode == Mode.CINEMA && depth >= 4) underruns = out.underruns();
            adapt(now, gapMs, depth);
            if (sync) synchronize(depth, now, gapMs, underruns > previous);
            if (tempo != null && tempo.due(extraPermille) && queue.takeWindow(tempo.window)) {
                pending = tempo.window;
                filter.process(pending, channels, clicks);
                limit = tempo.compress();
            } else {
                int need = priming ? (target * 48 + FRAMES - 1) / FRAMES : 1;
                int n = queue.poll(block, need);
                if (n < 0) throw new java.io.EOFException("Stream ended");
                if (n == 0) return true;
                if (n != block.length) throw new IOException("Incomplete audio block");
                pending = block;
                limit = n;
                filter.process(block, channels, clicks);
            }
            offset = 0;
            priming = false;
        }
        int written = out.write(pending, offset, limit - offset);
        if (written < 0 || written > limit - offset || written % LivePcm.FRAME_BYTES != 0)
            throw new IOException("Stereo output stopped");
        if (written == 0) {
            if (blockedSince < 0) blockedSince = now;
            if (now - blockedSince > 1500) throw new IOException("Audio output stalled");
            return false;
        }
        blockedSince = -1;
        if (tempo != null) tempo.account(written, extraPermille);
        offset += written;
        warmup = Math.max(0, warmup - written / LivePcm.FRAME_BYTES);
        if (!started) {
            out.start();
            started = true;
        }
        if (!sync && offset == limit) drift(queue.depth(), now);
        return true;
    }
}
