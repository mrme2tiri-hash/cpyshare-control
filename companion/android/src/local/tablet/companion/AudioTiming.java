package local.tablet.companion;

/** Time between completed reads, including any scheduling delays. */
final class AudioTiming {
    private long last = -1;
    volatile long gaps, peak;

    private long windowGaps, windowPeak;

    synchronized void read(long now) {
        if (last >= 0) {
            long interval = now - last;
            if (interval > 25) {
                gaps++;
                windowGaps++;
            }
            windowPeak = Math.max(interval, windowPeak);
            if (interval > peak) peak = interval;
        }
        last = now;
    }

    synchronized void beginWindow() {
        windowGaps = windowPeak = 0;
    }

    synchronized String window() {
        String result = describe(windowGaps, windowPeak);
        beginWindow();
        return result;
    }

    static String duration(long ms) {
        long seconds = ms / 1000;
        return String.format(java.util.Locale.ROOT, "%d:%02d:%02d",
                seconds / 3600, seconds / 60 % 60, seconds % 60);
    }

    // AudioTrack exposes a wrapping unsigned 32-bit playback head. Only
    // estimate frames still buffered locally, never network or speaker latency.
    static int pendingMs(long submitted, long played, int capacity) {
        int pending = (int)(submitted - played);
        return Math.round(Math.max(0, Math.min(capacity, pending)) / 48f);
    }

    synchronized String summary() { return describe(gaps, peak); }

    private static String describe(long gaps, long peak) {
        return gaps + (gaps == 1 ? " gap" : " gaps") + " >25 ms · max " + peak + " ms";
    }
}
