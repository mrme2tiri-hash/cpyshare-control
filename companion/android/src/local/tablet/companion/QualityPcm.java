package local.tablet.companion;

import java.io.IOException;

/** Direct audio only. Prime the output before starting, then write without
 * blocking network reads. Keep one bounded spill buffer for bursty sources. */
final class QualityPcm {
    interface Output extends LivePcm.Output {
        // The socket has its own reader. Only the playback thread may wait.
        default boolean waitForSpace() { return false; }
        void start();
        void pause();
    }

    private static final int FRAMES = LivePcm.BLOCK_BYTES / LivePcm.FRAME_BYTES;
    static final int MAX_FRAMES = LivePcm.RATE * 120 / 1000;
    private static final int MIN = 9 * FRAMES; // 24 ms
    private static final int STEP = 3 * FRAMES; // 8 ms
    private final Output out;
    private final byte[] pending = new byte[10 * LivePcm.BLOCK_BYTES];
    private int used, primed, target = MIN, underruns;
    private long stable, lastGrowth;
    private boolean playing;
    private long dropped;

    QualityPcm(Output out) {
        this.out = out;
        out.setBufferFrames(target);
        underruns = out.underruns();
    }

    long droppedFrames() { return dropped; }

    void play(byte[] data, long now) throws IOException {
        int count = out.underruns();
        if (playing && count > underruns) {
            // An empty output needs new samples. Increasing capacity alone
            // would leave it running on the edge of starvation.
            stable = now;
            if (lastGrowth == 0 || now - lastGrowth >= 1000) {
                out.pause();
                playing = false;
                primed = 0;
                target = Math.min(MAX_FRAMES, target + STEP);
                out.setBufferFrames(target);
                lastGrowth = now;
            }
        } else if (playing && target > MIN && now - stable >= 20000) {
            target -= STEP;
            out.setBufferFrames(target);
            stable = now;
        }
        underruns = count;
        System.arraycopy(data, 0, pending, used, LivePcm.BLOCK_BYTES);
        int total = used + LivePcm.BLOCK_BYTES;
        // Bursts can arrive faster than AudioTrack drains. Wait briefly for
        // space before consuming more of the input queue. A paused track
        // cannot drain, and a stalled output must never trap the worker.
        int n = 0, waits = 0;
        while (true) {
            int written = out.write(pending, total - n);
            if (written < 0 || written > total - n || written % LivePcm.FRAME_BYTES != 0)
                throw new IOException("Stereo output stopped.");
            n += written;
            if (n == total) break;
            if (written > 0) System.arraycopy(pending, written, pending, 0, total - n);
            if (!playing || waits++ >= 12 || !out.waitForSpace()) break;
        }
        if (!playing) {
            primed += n / LivePcm.FRAME_BYTES;
            // Some devices grant less space than requested.
            if (primed >= target || n < total) {
                out.start();
                playing = true;
                stable = now;
            }
        }
        used = Math.min(total - n, pending.length - LivePcm.BLOCK_BYTES);
        dropped += (total - n - used) / LivePcm.FRAME_BYTES;
        if (total - n > used) System.arraycopy(pending, total - n - used, pending, 0, used);
    }
}
