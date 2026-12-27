package local.tablet.companion;

/**
 * Small, occasional pitch-preserving speed increases for PCM16 at 48 kHz.
 * Align two overlapping windows at a similar waveform before crossfading.
 * Both channels use the same lag, including when their phases are opposite.
 */
final class StereoTempo {
    private static final int OVERLAP = 512;
    final byte[] window = new byte[2 * OVERLAP * LivePcm.FRAME_BYTES];
    // Thousandths of a frame owed. Charge for the actual lag, not the maximum.
    private int credit;

    boolean due(int extra) {
        if (extra == 0) credit = 0;
        return extra > 0 && credit >= OVERLAP * 1000;
    }

    void account(int bytes, int extra) {
        if (extra == 0) credit = 0;
        else credit += bytes / LivePcm.FRAME_BYTES * extra;
    }

    private int sample(int index) {
        return (window[index] & 255) | (window[index + 1] << 8);
    }

    int compress() {
        int lag = OVERLAP;
        long best = Long.MAX_VALUE;
        // Score a sparse set of stereo pairs, with early exit for poor matches.
        for (int shift = OVERLAP; shift >= 80; shift--) {
            long error = 0;
            for (int i = 0; i < OVERLAP * 4; i += 28) {
                int j = i + shift * 4;
                long left = sample(i) - sample(j), right = sample(i+2) - sample(j+2);
                error += left * left + right * right;
                if (error >= best) break;
            }
            if (error < best) {
                best = error;
                lag = shift;
                if (best == 0) break;
            }
        }
        for (int i = 0; i < OVERLAP * 4; i += 2) {
            int weight = i / 4;
            int value = (sample(i) * (OVERLAP - weight) + sample(i + lag * 4) * weight) >> 9;
            window[i] = (byte)value;
            window[i+1] = (byte)(value >> 8);
        }
        System.arraycopy(window, (OVERLAP + lag) * 4, window, OVERLAP * 4, (OVERLAP - lag) * 4);
        credit -= lag * 1000;
        return window.length - lag * 4;
    }
}
