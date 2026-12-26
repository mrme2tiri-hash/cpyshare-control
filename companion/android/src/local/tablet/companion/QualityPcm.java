package local.tablet.companion;

import java.io.IOException;

/** One Direct Audio receiver. The independent socket reader never waits for the sound device. */
final class QualityPcm {
    enum Mode {
        LOW("Low latency", 20, 80, 16),
        QUALITY("Quality", 60, 250, 24),
        CINEMA("Cinema", 150, 150, 24),
        STABILITY("Stability", 400, 800, 40);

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
    }

    static final int CAPACITY = 375; // One second, including the largest prime and burst margin.
    private static final int FRAMES = LivePcm.BLOCK_BYTES / LivePcm.FRAME_BYTES;
    private static final int RATE = LivePcm.RATE;
    private final Output out;
    private final Mode mode;
    private final ListeningPcm filter = new ListeningPcm();
    private final byte[] block = new byte[LivePcm.BLOCK_BYTES];
    private int offset = block.length;
    private int target, underruns, low = Integer.MAX_VALUE, high, correction;
    private long stableSince, windowStart, blockedSince = -1;
    private boolean started, priming = true, adjustable = true;
    private int refills, warmup;
    private long excessSince = -1;
    private int excessFloor, initialExcess;

    // Measure the trough of a burst cycle. Skip only audio that stayed
    // above the reserve for a full half second, never a single late packet.
    private void catchUp(PcmQueue queue, long now) {
        int keep = ((target + 16) * 48 + FRAMES - 1) / FRAMES;
        int excess = queue.depth() - keep;
        if (priming || excess < 12) {
            excessSince = -1;
        } else if (excessSince < 0) {
            excessSince = now;
            initialExcess = excessFloor = excess;
        } else {
            excessFloor = Math.min(excessFloor, excess);
            if (now - excessSince >= 500) {
                // Leave a burst that is already draining quickly alone.
                if (excessFloor * 2 >= initialExcess) queue.discardOldest(excessFloor);
                excessSince = -1;
                windowStart = now;
                low = Integer.MAX_VALUE;
                high = 0;
            }
        }
    }

    QualityPcm(Output output, Mode mode, long now) {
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

    private void adapt(long now, int gapMs) {
        int count = out.underruns();
        if (started && !priming && warmup == 0 && count > underruns) {
            // Let the empty track wait for a reserve. Never flush playable samples
            // merely because a large batch arrived, even after a long read gap.
            target = Math.min(mode.maxMs, Math.max(target + 16, Math.min(gapMs, 1000) + 12));
            stableSince = windowStart = now;
            low = Integer.MAX_VALUE;
            high = 0;
            priming = true;
            // Some mixers increment the counter while the track is still
            // starting. Give the new reserve time to reach the output.
            warmup = mode.outputMs * 48;
            refills++;
        } else if (now - stableSince >= 20000 && !priming) {
            target = Math.max(mode.minMs, target - 8);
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
        if (offset == block.length) {
            // The original Cinema path kept feeding a nonempty output queue.
            // A delayed underrun report alone should not start another refill.
            if (mode == Mode.CINEMA && queue.depth() >= 4) underruns = out.underruns();
            adapt(now, gapMs);
            catchUp(queue, now);
            int need = priming ? (target * 48 + FRAMES - 1) / FRAMES : 1;
            int n = queue.poll(block, need);
            if (n < 0) throw new java.io.EOFException("Stream ended");
            if (n == 0) return true;
            if (n != block.length) throw new IOException("Incomplete audio block");
            filter.process(block, channels, clicks);
            offset = 0;
            priming = false;
        }
        int written = out.write(block, offset, block.length - offset);
        if (written < 0 || written > block.length - offset || written % LivePcm.FRAME_BYTES != 0)
            throw new IOException("Stereo output stopped");
        if (written == 0) {
            if (blockedSince < 0) blockedSince = now;
            if (now - blockedSince > 1500) throw new IOException("Audio output stalled");
            return false;
        }
        blockedSince = -1;
        offset += written;
        warmup = Math.max(0, warmup - written / LivePcm.FRAME_BYTES);
        if (!started) {
            out.start();
            started = true;
        }
        if (offset == block.length) drift(queue.depth(), now);
        return true;
    }
}
