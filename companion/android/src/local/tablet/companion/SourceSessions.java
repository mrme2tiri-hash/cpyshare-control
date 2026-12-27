package local.tablet.companion;

import android.app.*;
import android.content.*;
import android.media.session.MediaSessionManager;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.widget.*;
import java.nio.charset.StandardCharsets;

/** System authorization for getActiveSessions on the sender. No notifications are read. */
public final class SourceSessions extends NotificationListenerService {
    static boolean allowed(Context c) {
        return c.getSystemService(NotificationManager.class)
                .isNotificationListenerAccessGranted(new ComponentName(c, SourceSessions.class));
    }

    static byte[] snapshot(Context c) {
        String result;
        SharedPreferences prefs = c.getSharedPreferences("direct", MODE_PRIVATE);
        try {
            if (!prefs.getBoolean("remoteMedia", false) || !prefs.getBoolean("shareMediaInfo", false))
                result = "{\"error\":\"disabled\"}";
            else if (!allowed(c)) result = "{\"error\":\"denied\"}";
            else result = MediaReader.read(c.getSystemService(MediaSessionManager.class),
                    new ComponentName(c, SourceSessions.class)).toString();
        } catch (SecurityException denied) { result = "{\"error\":\"denied\"}"; }
        catch (Exception unsupported) { result = "{\"error\":\"helper\"}"; }
        return result.getBytes(StandardCharsets.UTF_8);
    }

    static void option(Activity activity, LinearLayout settings, int ink) {
        SharedPreferences prefs = activity.getSharedPreferences("direct", Context.MODE_PRIVATE);
        CheckBox button = new CheckBox(activity);
        button.setText("Share media info with Android capture controls");
        button.setTextColor(ink);
        button.setMinHeight((int)(48 * activity.getResources().getDisplayMetrics().density));
        button.setChecked(prefs.getBoolean("shareMediaInfo", false));
        button.setOnClickListener(v -> {
            boolean on = button.isChecked();
            button.setChecked(false);
            prefs.edit().putBoolean("shareMediaInfo", false).apply();
            if (!on) return;
            new AppDialog(activity).setTitle("Share current media details?")
                    .setMessage("With remote controls enabled, connected listeners can see the active player, title, artist, artwork and timing. Android requires notification access on this sender. This is a broad permission. cpyshare only queries media sessions. Direct ADB does not need it.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton(allowed(activity) ? "Enable" : "Open settings", (d, i) -> {
                        if (!allowed(activity)) {
                            try { activity.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
                            catch (RuntimeException missing) {
                                Toast.makeText(activity, "Notification access settings unavailable.", Toast.LENGTH_LONG).show();
                                return;
                            }
                        }
                        prefs.edit().putBoolean("shareMediaInfo", true).apply();
                        button.setChecked(true);
                    }).show();
        });
        settings.addView(button, -1, -2);
    }
}
