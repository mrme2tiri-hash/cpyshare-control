package local.tablet.companion;

import java.io.IOException;

/** Receiver-only processing. Keep the same TLS stream and AudioTrack across changes. */
final class ListeningPcm {
    static final int STEREO = 0, MONO = 1, LEFT = 2, RIGHT = 3;
    interface Output extends QualityPcm.Output { void flush(); }
    private final Output output;
    private QualityPcm buffered;
    private LivePcm live;
    private long dropped;
    private final Filter left = new Filter(), right = new Filter();
    private boolean filtering;

    ListeningPcm(Output output) { this.output = output; }

    long repaired() { return left.repaired + right.repaired; }
    long droppedFrames() { return dropped + (buffered == null ? 0 : buffered.droppedFrames()); }

    void play(byte[] data, long now, boolean quality, int channels, boolean reduce) throws IOException {
        if (quality && buffered == null) {
            if (live != null) {
                output.pause();
                output.flush();
            }
            live = null;
            buffered = new QualityPcm(output);
        } else if (!quality && live == null) {
            if (buffered != null) {
                dropped += buffered.droppedFrames();
                output.pause();
                // Catch up immediately instead of carrying the old delay into low latency.
                output.flush();
            }
            buffered = null;
            live = new LivePcm(output, 192);
            output.start();
        }
        process(data, channels, reduce);
        if (quality) buffered.play(data, now);
        else live.play(data, now);
    }

    private static int sample(byte[] pcm, int i) { return (pcm[i] & 255) | (pcm[i+1] << 8); }
    private static void put(byte[] pcm, int i, int value) {
        pcm[i] = (byte)value;
        pcm[i+1] = (byte)(value >> 8);
    }

    void process(byte[] pcm, int channels, boolean reduce) {
        if (reduce && !filtering) { left.reset(); right.reset(); }
        filtering = reduce;
        if (!reduce && channels == STEREO) return;
        for (int i = 0; i < pcm.length; i += 4) {
            int l = sample(pcm, i), r = sample(pcm, i+2);
            if (reduce) { l = left.next(l); r = right.next(r); }
            if (channels == MONO) l = r = (l + r) / 2;
            else if (channels == LEFT) r = l;
            else if (channels == RIGHT) l = r;
            put(pcm, i, l);
            put(pcm, i+2, r);
        }
    }

    // Two samples of lookahead (~42 microseconds). Only bridge a large isolated
    // impulse when the adjacent samples agree and both outside slopes are quiet.
    private static final class Filter {
        int a, b, c, d, count;
        long repaired;
        void reset() { count = a = b = c = d = 0; }
        int next(int e) {
            if (count < 4) count++;
            else {
                int gap = Math.min(Math.abs(c-b), Math.abs(c-d));
                int context = Math.max(Math.abs(b-d), Math.max(Math.abs(b-a), Math.abs(e-d)));
                if (gap > 4096 && gap > 6 * context && ((c>b && c>d) || (c<b && c<d))) {
                    c = (b+d)/2;
                    repaired++;
                }
            }
            int result = c;
            a = b; b = c; c = d; d = e;
            return result;
        }
    }
}
