package local.tablet.companion;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;

/** Foreground lifetime for the live ADB connection, independent of both audio services. */
public final class VideoService extends Service {
    static Runnable stopViewer;
    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int id) {
        if (stopViewer == null || intent == null || "stop".equals(intent.getAction())) {
            if (stopViewer != null) stopViewer.run();
            stopSelf();
            return START_NOT_STICKY;
        }
        String channel = "direct-video";
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(channel, "Direct video", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 73, new Intent(this, VideoActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 73, new Intent(this, VideoService.class)
                .setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        Notification card = new Notification.Builder(this, channel).setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Direct video").setContentText("Return to preview")
                .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
                .addAction(new Notification.Action.Builder(null, "Stop video", stop).build()).build();
        startForeground(73, card, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        if (stopViewer != null) stopViewer.run();
        super.onDestroy();
    }
}
