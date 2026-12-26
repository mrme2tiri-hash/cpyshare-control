package local.tablet.companion;

/** Time between completed reads, including any scheduling delays. */
final class AudioTiming {
    private long last = -1;
    volatile long gaps, peak;

    void read(long now) {
        if (last >= 0) {
            long interval = now - last;
            if (interval > 25) gaps++;
            if (interval > peak) peak = interval;
        }
        last = now;
    }

    String summary() {
        return gaps + " gaps >25 ms · max " + peak + " ms";
    }
}
