package local.tablet.companion;

import android.content.SharedPreferences;

enum VideoMode {
    LATENCY("Latency", 4, "Prioritizes fast responses to taps and swipes."),
    ADAPTIVE("Adaptive", 4, "Adjusts video quality as your connection changes."),
    QUALITY("Quality", 8, "Keeps fine details sharp. Uses more data.");

    static final int TCP_MAX_MBPS = 24;
    final String label, description;
    final int mbps;

    VideoMode(String label, int mbps, String description) {
        this.label = label;
        this.mbps = mbps;
        this.description = description;
    }

    static VideoMode saved(SharedPreferences prefs, String prefix) {
        String name = prefs.getString(prefix + "VideoMode", null);
        for (VideoMode mode : values()) if (mode.name().equals(name)) return mode;
        if (prefs.contains(prefix + "VideoQuality"))
            return prefs.getBoolean(prefix + "VideoQuality", false) ? QUALITY : LATENCY;
        return ADAPTIVE;
    }

    String options() { return options(mbps); }

    String options(int mbps) {
        return "max_size=1280 max_fps=30 video_bit_rate=" + mbps * 1000000;
    }

    // A long gap alone can just be a motionless screen. Only act on
    // growth in receiver time relative to source presentation timestamps.
    static final class Backlog {
        enum Action { PLAY, SKIP, RESET, RECONNECT }
        private long resetAfter, reconnectAfter;
        private int slow, severe, reconnects;
        private boolean skipping;

        void newSession() {
            slow = severe = 0;
            skipping = false;
        }

        Action sample(long now, long lag, boolean keyframe) {
            slow = lag >= 900 ? slow + 1 : 0;
            severe = lag >= 2500 ? severe + 1 : 0;
            // A keyframe cannot jump ahead of seconds of queued TCP data.
            if ((severe >= 2 || lag >= 5000) && reconnects < 2 && now >= reconnectAfter) {
                reconnects++;
                reconnectAfter = now + 30000;
                resetAfter = now + 6000;
                return Action.RECONNECT;
            }
            if (slow >= 3 && now >= resetAfter && !skipping) {
                resetAfter = now + 10000;
                skipping = true;
                return Action.RESET;
            }
            if (keyframe) skipping = false;
            return skipping ? Action.SKIP : Action.PLAY;
        }
    }

    // Relative delay cancels out clock differences between the two devices.
    static final class Rate {
        private long baseline, previous, changed;
        private int slow;
        private boolean initialized;
        private int rate;
        Rate() { this(4); }
        Rate(int initial) { rate = initial; }

        int sample(long now, long pts) { return sample(now, pts, false); }

        int sample(long now, long pts, boolean tcp) {
            long offset = now - pts;
            if (!initialized || now - previous > 2000 || offset < baseline - 1000) {
                initialized = true;
                baseline = offset;
                changed = now;
                slow = 0;
            }
            previous = now;
            baseline = Math.min(baseline, offset);
            long backlog = offset - baseline;
            slow = backlog > 100 ? slow + 1 : 0;
            if (slow >= 3 && now - changed >= 750) {
                rate = Math.max(1, rate / 2);
                baseline = offset;
                changed = now;
                slow = 0;
            } else if (backlog < 40 && now - changed >= (tcp ? 3000 : 6000)) {
                rate = tcp ? Math.min(TCP_MAX_MBPS, rate + Math.max(1, rate / 2))
                        : Math.min(8, rate + 1);
                changed = now;
            }
            return rate;
        }
    }
}
