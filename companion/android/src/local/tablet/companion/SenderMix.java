package local.tablet.companion;

/** Linear gain, signed little-endian PCM16. Mix before fan-out to listeners. */
final class SenderMix {
    static final int MEDIA = 0, MIC = 1, BOTH = 2;
    static volatile int mode;
    static volatile int media = 65, mic = 85;

    static int sample(byte[] b, int i) {
        return (b[i] & 255) | (b[i + 1] << 8);
    }

    static void apply(byte[] stereo, int count, byte[] mono, int available, int mediaGain, int micGain) {
        for (int i = 0; i + 3 < count; i += 4) {
            int voice = i / 2 + 1 < available ? sample(mono, i / 2) * micGain : 0;
            for (int j = i; j < i + 4; j += 2) {
                int sum = (sample(stereo, j) * mediaGain + voice) / 100;
                int value = Math.max(-32768, Math.min(32767, sum));
                stereo[j] = (byte)value;
                stereo[j+1] = (byte)(value >> 8);
            }
        }
    }
}
