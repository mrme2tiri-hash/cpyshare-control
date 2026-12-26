package local.tablet.companion;

/** Receiver-only channel mapping and optional click repair. */
final class ListeningPcm {
    static final int STEREO = 0, MONO = 1, LEFT = 2, RIGHT = 3;
    private final Filter left = new Filter(), right = new Filter();
    private boolean filtering;

    long repaired() { return left.repaired + right.repaired; }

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
