package local.tablet.companion;

/** Per-source policy. A rate change restarts scrcpy, so require sustained evidence. */
final class AdaptiveOpus {
    private long elapsed, clean, firstBad;
    private int bad;

    static int fixed(int choice) {
        return choice == 1 ? 96000 : choice == 2 ? 128000 : choice == 3 ? 192000 : 0;
    }

    static int limit(int requested, int ceiling) {
        return requested == 96000 || requested == 128000 ? Math.min(requested, ceiling) : ceiling;
    }

    int sample(long ms, boolean interrupted, int readMs, int current, int ceiling) {
        elapsed += ms;
        if (elapsed < 10000) return current;
        if (elapsed - firstBad > 60000) bad = 0;
        if (interrupted && readMs >= 150) {
            if (bad++ == 0) firstBad = elapsed;
        }
        clean = interrupted || readMs >= 150 ? 0 : clean + ms;
        if (elapsed >= 45000 && bad >= 3 && current > 96000)
            return current > 128000 ? 128000 : 96000;
        if (clean >= 600000 && current < ceiling)
            return Math.min(ceiling, current == 96000 ? 128000 : 192000);
        return current;
    }
}
