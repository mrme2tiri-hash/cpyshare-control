package local.tablet.companion;

import android.app.*;
import android.content.*;
import android.os.*;
import android.provider.Settings;
import android.widget.TextView;
import java.nio.charset.StandardCharsets;

/** Keep the system's temporary pairing screen open on a single display. */
public final class PairReply extends BroadcastReceiver {
    private static final String CHANNEL = "wireless-pairing", FIELD = "pairing";
    private static final int ID = 49;

    static void prepare(Activity activity, TextView status) {
        NotificationManager manager = activity.getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "Wireless debugging setup",
                NotificationManager.IMPORTANCE_HIGH));
        if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(CHANNEL).getImportance() == 0) {
            new AlertDialog.Builder(activity).setTitle("Allow pairing notifications")
                    .setMessage("Enable notifications for cpyshare and Wireless debugging setup, then tap Use notification again.")
                    .setPositiveButton("Notification settings", (d, i) -> {
                        try { activity.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())); }
                        catch (RuntimeException missing) { status.setText("Open app notification settings manually."); }
                    }).setNegativeButton("Cancel", null).show();
            return;
        }
        Intent intent = new Intent(activity, PairReply.class)
                .putExtra("expires", SystemClock.elapsedRealtime() + 120000);
        PendingIntent reply = PendingIntent.getBroadcast(activity, ID, intent, PendingIntent.FLAG_CANCEL_CURRENT
                | PendingIntent.FLAG_ONE_SHOT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0));
        RemoteInput input = new RemoteInput.Builder(FIELD).setLabel("Pairing port and code, e.g. 37123 012345")
                .setAllowFreeFormInput(true).build();
        Notification.Action.Builder action = new Notification.Action.Builder(
                android.R.drawable.ic_lock_lock, "Enter port and code", reply).addRemoteInput(input);
        if (Build.VERSION.SDK_INT >= 31) action.setAuthenticationRequired(true);
        manager.notify(ID, notification(activity, "Choose Pair device with pairing code, then reply with the pairing port and six digits separated by a space.")
                .setOngoing(true).setTimeoutAfter(120000).addAction(action.build()).build());
        status.setText("Reply to the pairing notification within two minutes. Then enter the connection port.");
        new AlertDialog.Builder(activity).setTitle("Check the notification shade")
                .setMessage("Pull down and expand Pair this device. In Developer options open Wireless debugging → Pair device with pairing code. Keep that screen open and reply with the pairing port and code within two minutes.")
                .setPositiveButton("Developer options", (d,i) -> {
                    try { activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)); }
                    catch (RuntimeException missing) { status.setText("Open Wireless debugging and reply to the notification."); }
                }).setNeutralButton("Notification settings", (d,i) -> {
                    try { activity.startActivity(new Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName())
                            .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL)); }
                    catch (RuntimeException missing) { status.setText("Check app notification settings."); }
                }).setNegativeButton("Cancel", (d,i) -> manager.cancel(ID)).show();
    }

    private static Notification.Builder notification(Context c, String text) {
        return new Notification.Builder(c, CHANNEL).setSmallIcon(android.R.drawable.ic_lock_lock)
                .setVisibility(Notification.VISIBILITY_SECRET).setContentTitle("Pair this device")
                .setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text))
                .setLocalOnly(true).setTimeoutAfter(60000);
    }

    @Override public void onReceive(Context c, Intent intent) {
        NotificationManager manager = c.getSystemService(NotificationManager.class);
        manager.cancel(ID);
        Bundle result = RemoteInput.getResultsFromIntent(intent);
        long left = intent.getLongExtra("expires", 0) - SystemClock.elapsedRealtime();
        if (left <= 0 || left > 120000 || result == null) return;
        String[] parts = result.getCharSequence(FIELD, "").toString().trim().split("[ :]+");
        int port;
        try {
            if (parts.length != 2 || !WirelessAdb.validCode(parts[1])) throw new java.io.IOException();
            port = WirelessAdb.port(parts[0]);
        } catch (java.io.IOException invalid) {
            manager.notify(ID, notification(c, "Invalid port or code. Start pairing again.").build());
            return;
        }
        byte[] code = parts[1].getBytes(StandardCharsets.US_ASCII);
        PendingResult pending = goAsync();
        new Thread(() -> {
            try { manager.notify(ID, notification(c, AdbSetup.pair(c, null, port, code)).build()); }
            finally { pending.finish(); }
        }, "adb-local-pair").start();
    }
}
