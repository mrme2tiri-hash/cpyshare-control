package local.tablet.companion;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.widget.Toast;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/** Private, bounded app history. Only pass controlled events and numeric diagnostics. */
final class AppLog {
    private static final int EXPORT = 6841;
    private static final ExecutorService io = Executors.newSingleThreadExecutor();
    private static final String NAME = "app-events.txt";
    private static final int LIMIT = 1024 * 1024;
    private static String timestamp(long millis) {
        SimpleDateFormat date = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT);
        date.setTimeZone(TimeZone.getTimeZone("UTC"));
        return date.format(new Date(millis));
    }

    static void event(Context context, String message) {
        Context app;
        try { app = context.getApplicationContext(); }
        catch (RuntimeException unavailable) { return; }
        if (app == null) return;
        long time = System.currentTimeMillis();
        io.execute(() -> append(app, time, message));
    }

    static synchronized void append(Context app, long time, String message) {
        try {
            File file = new File(app.getNoBackupFilesDir(), NAME);
            if (file.length() >= LIMIT && !file.renameTo(new File(file.getParentFile(), NAME + ".1"))) return;
            try (FileOutputStream stream = new FileOutputStream(file, true)) {
                stream.write((timestamp(time) + "  " + message.replace('\n', ' ') + "\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ignored) { }
    }

    static void save(Activity a) {
        try {
            a.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain")
                    .putExtra(Intent.EXTRA_TITLE, "cpyshare-log-" + System.currentTimeMillis() + ".txt"), EXPORT);
        } catch (RuntimeException error) {
            Toast.makeText(a, "No document picker available.", Toast.LENGTH_LONG).show();
        }
    }

    static boolean result(Activity a, int request, int result, Intent data) {
        if (request != EXPORT) return false;
        if (result != Activity.RESULT_OK || data == null || data.getData() == null) return true;
        Uri uri = data.getData();
        Context app = a.getApplicationContext();
        io.execute(() -> {
            boolean saved = false;
            try {
                try (OutputStream out = app.getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new IOException();
                    write(app, out);
                }
                saved = true;
            } catch (IOException | RuntimeException ignored) { }
            String text = saved ? "App log saved." : "Could not save app log. Try another location.";
            a.runOnUiThread(() -> Toast.makeText(app, text, Toast.LENGTH_LONG).show());
        });
        return true;
    }

    static void write(Context app, OutputStream out) throws IOException {
        StringBuilder header = new StringBuilder("cpyshare app log · UTC · Android API " + Build.VERSION.SDK_INT);
        try {
            header.append(" · build ").append(app.getPackageManager().getPackageInfo(app.getPackageName(), 0).getLongVersionCode());
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
        header.append("\nExported ").append(timestamp(System.currentTimeMillis())).append("\n");
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                for (ApplicationExitInfo exit : app.getSystemService(ActivityManager.class)
                        .getHistoricalProcessExitReasons(app.getPackageName(), 0, 5)) {
                    header.append(timestamp(exit.getTimestamp())).append("  Android process exit reason=")
                            .append(exit.getReason()).append(" status=").append(exit.getStatus()).append("\n");
                }
            } catch (RuntimeException ignored) { }
        }
        out.write(header.toString().getBytes(StandardCharsets.UTF_8));
        byte[] buffer = new byte[8192];
        for (String name : new String[]{NAME + ".1", NAME}) {
            File file = new File(app.getNoBackupFilesDir(), name);
            if (!file.isFile()) continue;
            try (FileInputStream in = new FileInputStream(file)) {
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            }
        }
    }
}
