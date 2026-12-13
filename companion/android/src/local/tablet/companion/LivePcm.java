package local.tablet.companion;

import java.io.IOException;

/** Bounded, frame-aligned playback for a live 48 kHz stereo stream. */
final class LivePcm {
    static final int RATE = 48000;
    static final int FRAME_BYTES = 4;
    static final int BLOCK_BYTES = 128 * FRAME_BYTES;
    // Reserve room to recover on links that deliver audio in large bursts.
    // The initial active buffer request is only 256–480 frames.
    static final int MAX_FRAMES = RATE * 48 / 1000;

    interface Output {
        int write(byte[] pcm, int bytes);
        int underruns();
        void setBufferFrames(int frames);
    }

    private final Output output;
    private final int period;
    private final byte[] pending = new byte[3 * BLOCK_BYTES];
    private int used, target, underruns;
    private long lastPacket, nextCheck, stableSince, recentUnderrunUntil;

    LivePcm(Output output, int framesPerBurst) {
        this.output = output;
        period = framesPerBurst > 0 ? Math.max(128, Math.min(240, framesPerBurst)) : 192;
        target = 2 * period;
        output.setBufferFrames(target);
    }

    void discardPending() {
        used = 0;
        nextCheck = 0;
    }

    void play(byte[] block, long now) throws IOException {
        if (nextCheck == 0 || now - lastPacket > 100) {
            // Ignore starvation during a pause, including silent PC keepalives.
            used = 0;
            underruns = output.underruns();
            stableSince = now;
            recentUnderrunUntil = 0;
            nextCheck = now + 1000;
        } else if (now >= nextCheck) {
            int count = output.underruns();
            int previous = target;
            if (count > underruns) {
                // A single scheduling hiccup should not raise latency for the
                // next 20 seconds. Grow only when starvation repeats.
                if (count - underruns > 1 || now <= recentUnderrunUntil) {
                    target = Math.min(MAX_FRAMES, target + period);
                }
                recentUnderrunUntil = now + 3000;
                stableSince = now;
            } else if (now - stableSince >= 20000) {
                target = Math.max(2 * period, target - period);
                stableSince = now;
            }
            if (target != previous) output.setBufferFrames(target);
            underruns = count;
            nextCheck = now + 1000;
        }
        lastPacket = now;

        // Keep draining TLS even when the audio device is full. After a stall
        // keep only the newest two blocks (5.33 ms) for the next partial write.
        System.arraycopy(block, 0, pending, used, BLOCK_BYTES);
        int total = used + BLOCK_BYTES;
        int written = output.write(pending, total);
        if (written < 0 || written > total || written % FRAME_BYTES != 0) {
            throw new IOException("Audio output stopped.");
        }
        used = Math.min(total - written, 2 * BLOCK_BYTES);
        if (used != 0) System.arraycopy(pending, total - used, pending, 0, used);
    }
}
