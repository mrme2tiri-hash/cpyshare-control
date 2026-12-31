package local.tablet.companion;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.PowerManager;
import android.os.SystemClock;

/** Main-thread checkpoint for Android service restarts. Never persist an invite or projection grant. */
final class ListeningRecovery {
    static final String RESTORE = "restoreListening";
    private static final String[] FLAGS = {"adbWireless", "adbOpus", "pcSpeakers", "tvSpeakers", "savedBridge", "tcpFallback"};
    private static boolean deferred;

    private static SharedPreferences state(Context c) {
        return c.getSharedPreferences("listening-recovery", Context.MODE_PRIVATE);
    }

    static boolean enabled(Context c) {
        return c.getSharedPreferences("direct", 0).getBoolean("recover", false);
    }

    static void clear(Context c) {
        deferred = false;
        state(c).edit().clear().apply();
    }

    static void save(Context c, DirectAudioService.Peer[] peers) {
        if (!enabled(c) || DirectAudioService.paused) { clear(c); return; }
        SharedPreferences.Editor edit = state(c).edit();
        int count = 0;
        for (DirectAudioService.Peer peer : peers) {
            if (peer == null || !peer.connected || peer.retry == null || peer.mix == null) continue;
            Intent i = peer.retry;
            String address = i.getStringExtra("tvAddress");
            if (address == null && !i.getBooleanExtra("savedBridge", false)) continue;
            String prefix = count++ + ".";
            edit.putString(prefix + "address", address).putInt(prefix + "port", i.getIntExtra("adbPort", 5555));
            for (String flag : FLAGS) edit.putBoolean(prefix + flag, i.getBooleanExtra(flag, false));
            edit.putInt(prefix + "level", peer.mix.level).putBoolean(prefix + "mute", peer.mix.muted);
        }
        edit.putInt("count", count).apply();
    }

    static Intent[] take(Context c) {
        SharedPreferences p = state(c);
        long now = SystemClock.elapsedRealtime();
        long age = now - p.getLong("last", -60000);
        int count = p.getInt("count", 0);
        if (!enabled(c) || count < 1 || count > 2 || (age >= 0 && age < 60000)) {
            clear(c);
            return new Intent[0];
        }
        Intent[] result = new Intent[count];
        for (int n = 0; n < count; n++) {
            String prefix = n + ".";
            Intent i = new Intent("receive");
            String address = p.getString(prefix + "address", null);
            if (address != null) i.putExtra("tvAddress", address).putExtra("adbPort", p.getInt(prefix + "port", 5555));
            for (String flag : FLAGS) i.putExtra(flag, p.getBoolean(prefix + flag, false));
            result[n] = i.putExtra("restoreDual", count == 2).putExtra("restoreLevel", p.getInt(prefix + "level", 100))
                    .putExtra("restoreMute", p.getBoolean(prefix + "mute", false));
        }
        p.edit().clear().putLong("last", now).apply();
        return result;
    }

    static void restart(Context c) {
        if (!enabled(c) || state(c).getInt("count", 0) == 0) return;
        try {
            c.startForegroundService(new Intent(c, DirectAudioService.class).setAction(RESTORE));
            deferred = false;
            AppLog.event(c, "Listening recovery requested");
        } catch (RuntimeException error) {
            deferred = true;
            AppLog.event(c, "Recovery deferred until audio screen opens · " + error.getClass().getSimpleName());
        }
    }

    static void resume(Context c) {
        if (deferred && !DirectAudioService.active) restart(c);
    }

    static String battery(Context c) {
        PowerManager power = c.getSystemService(PowerManager.class);
        boolean restricted = c.getSystemService(ActivityManager.class).isBackgroundRestricted();
        boolean exempt = power.isIgnoringBatteryOptimizations(c.getPackageName());
        return (restricted ? "Background restricted" : "Background allowed")
                + (exempt ? " · Battery optimization exempt" : " · Battery optimization enabled")
                + (power.isPowerSaveMode() ? " · Power saver on" : "")
                + (power.isDeviceIdleMode() ? " · Device idle" : "");
    }
}
