package local.tablet.companion;

/** Per-source decisions. All times are elapsed realtime in milliseconds. */
final class AudioRecovery {
    static final int MAX_RETRIES = 2;
    private static final long STALL = 8000;
    private long since, stableSince = -1;

    static boolean canRetry(int attempts) { return attempts < MAX_RETRIES; }

    void resume(long now) {
        since = now;
        stableSince = -1;
    }

    // Audio samples containing silence are still continuous input. Never
    // use signal amplitude or the count of packets in one short sample.
    boolean stalled(long now, long lastRead, boolean paused) {
        if (paused) {
            resume(now);
            return false;
        }
        long age = now - Math.max(since, lastRead);
        if (age > 1000 || lastRead <= since) stableSince = -1;
        else if (stableSince < 0) stableSince = now;
        return age >= STALL;
    }

    boolean recovered(long now) {
        return stableSince >= 0 && now - stableSince >= 30000;
    }

    // A new playback output gets its own stability window. The service
    // consumes the single opportunity on the connection, across outputs.
    static final class Startup {
        enum Decision { WAIT, KEEP, SYNC }
        private long duration;
        private int minimum = Integer.MAX_VALUE;
        Decision sample(long elapsed, long incoming, long played, int excess,
                        boolean interrupted) {
            if (interrupted || elapsed < 1 || elapsed > 3000
                    || incoming < 43 * elapsed || incoming > 53 * elapsed
                    || played < 45 * elapsed || played > 51 * elapsed) {
                duration = 0;
                minimum = Integer.MAX_VALUE;
                return Decision.WAIT;
            }
            duration += elapsed;
            minimum = Math.min(minimum, excess);
            if (duration < 4000) return Decision.WAIT;
            return minimum >= 120 ? Decision.SYNC : Decision.KEEP;
        }
    }
}
