package local.tablet.companion;

/** Convert the optional capture formats into the existing PCM1 wire format.
 * One instance belongs to a capture session. No per-block allocation. */
final class CapturePcm {
    enum Mode {
        STANDARD("Standard", "48 kHz stereo", 48000, 2),
        COMPATIBILITY("Compatibility", "44.1 kHz stereo", 44100, 2),
        MONO("Native mono", "48 kHz mono", 48000, 1),
        CINEMA("Cinema", "48 kHz stereo · larger buffer", 48000, 2);

        final String label, description;
        final int rate, channels;
        Mode(String label, String description, int rate, int channels) {
            this.label = label;
            this.description = description;
            this.rate = rate;
            this.channels = channels;
        }
        static Mode from(String value) {
            for (Mode mode : values()) if (mode.name().equals(value)) return mode;
            return STANDARD;
        }
        int bufferBytes(int minimum) {
            return Math.max(minimum, this == CINEMA ? 48000 / 4 * LivePcm.FRAME_BYTES : 16384);
        }
    }

    final Mode mode;
    // At most 256 output frames, even when upsampling 235 frames by 160/147.
    final byte[] input;
    final byte[] output;
    private int phase, previousL, previousR;
    private boolean started;
    long jumpsL, jumpsR;

    CapturePcm(Mode mode) {
        this.mode = mode;
        input = new byte[(mode.rate == 44100 ? 235 : 256) * 2 * mode.channels];
        output = mode == Mode.STANDARD || mode == Mode.CINEMA ? input : new byte[PcmQueue.BYTES];
    }

    private static int sample(byte[] bytes, int i) {
        return (bytes[i] & 255) | (bytes[i + 1] << 8);
    }

    private void write(int i, int left, int right) {
        output[i] = (byte)left;
        output[i+1] = (byte)(left >> 8);
        output[i+2] = (byte)right;
        output[i+3] = (byte)(right >> 8);
    }

    int convert(int bytes) {
        int stride = 2 * mode.channels;
        if (bytes <= 0 || bytes > input.length || bytes % stride != 0)
            throw new IllegalArgumentException("Invalid capture block");
        int used = 0;
        for (int i = 0; i < bytes; i += stride) {
            int l = sample(input, i);
            int r = stride == 2 ? l : sample(input, i+2);
            if (!started) {
                previousL = l;
                previousR = r;
                started = true;
            }
            // Large changes are diagnostic hints. Real transients count too.
            if (Math.abs(l - previousL) >= 32768) jumpsL++;
            if (stride == 4 && Math.abs(r - previousR) >= 32768) jumpsR++;
            if (mode.rate == 44100) {
                // Integer phase carries fractional time across partial reads.
                while (phase < 160) {
                    write(used, (previousL * (160-phase) + l * phase) / 160,
                            (previousR * (160-phase) + r * phase) / 160);
                    used += 4;
                    phase += 147;
                }
                phase -= 160;
            } else {
                if (stride == 2) write(used, l, l);
                used += 4;
            }
            previousL = l;
            previousR = r;
        }
        return used;
    }
}
