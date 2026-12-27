package local.tablet.companion;

import android.content.Context;
import android.os.*;
import com.tananaev.adblib.*;
import java.io.*;
import java.util.UUID;
import java.util.function.Consumer;
import org.json.JSONObject;

/** One background worker per connected source. Never delay audio or key delivery on a metadata read. */
final class AdbMedia extends Thread {
    private final Context context;
    private AdbConnection adb;
    private String host;
    private int port;

    static AdbMedia paired(Context c, String host, Consumer<NowPlaying> publish) {
        android.content.SharedPreferences prefs = c.getSharedPreferences("direct", Context.MODE_PRIVATE);
        String key = SharingDevices.key(host);
        int port = prefs.getInt(key + "TlsPort", 0);
        if (!SharingDevices.saved(prefs).contains(host) || !prefs.getBoolean(key + "Wireless", false)
                || port < 1024 || port > 65535 || !WirelessAdb.pinned(c, host)) return null;
        AdbMedia reader = new AdbMedia(c, null, publish);
        reader.host = host;
        reader.port = port;
        return reader;
    }
    private final Consumer<NowPlaying> publish;
    private volatile boolean closed;
    private boolean refresh;
    private final Handler timer = new Handler(Looper.getMainLooper());
    private final Runnable timeout = this::interrupt;

    AdbMedia(Context owner, AdbConnection adb, Consumer<NowPlaying> publish) {
        super("adb-media");
        this.context = owner.getApplicationContext();
        this.adb = adb;
        this.publish = publish;
    }

    synchronized void refresh() { refresh = true; notifyAll(); }
    void closeReader() { closed = true; interrupt(); }

    private synchronized void delay(long ms) throws InterruptedException {
        if (!closed && !refresh) wait(ms);
        refresh = false;
    }

    // Reading a stream after the remote ADB CLSE can lose the last packet on older adblib.
    // Keep the command alive through an explicit end marker and close it locally.
    private static final String DUMP = "shell:dumpsys -t 3 media_session 2>&1 | grep -E "
            + "'^[[:space:]]*(package(Name)?=|active=|state=PlaybackState|metadata:|duration=|Permission [Dd])' "
            + "| head -n 160; echo uptime=$(cut -d' ' -f1 /proc/uptime 2>/dev/null); echo CPYEND; sleep 1";

    private NowPlaying fallback(String reason) {
        timer.postDelayed(timeout, 5500);
        try (AdbStream stream = adb.open(DUMP)) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            while (data.size() < 98304 && !closed) {
                byte[] packet = stream.read();
                data.write(packet, 0, Math.min(packet.length, 98304 - data.size()));
                String text = data.toString("UTF-8");
                if (text.contains("CPYEND")) return NowPlaying.dump(text, reason);
            }
        } catch (Exception ignored) {
            return NowPlaying.unavailable(reason + " · ADB media query failed.");
        } finally { timer.removeCallbacks(timeout); }
        return NowPlaying.unavailable("Sharing device returned an incomplete media report.");
    }

    static JSONObject response(InputStream input) throws Exception {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int i = 0; i < 65536; i++) {
            int b = input.read();
            if (b < 0) break;
            if (b != '\n') { line.write(b); continue; }
            String text = line.toString("UTF-8");
            if (text.startsWith("CPYMEDIA ")) return new JSONObject(text.substring(9));
            line.reset();
        }
        throw new IOException("Missing media response");
    }

    private static final class Badge {
        final String label;
        final android.graphics.Bitmap icon;
        Badge(JSONObject value) {
            label = value.optString("label");
            icon = NowPlaying.decode(value.optString("icon"));
        }
    }

    private String monitor() {
        String path = "/data/local/tmp/cpyshare-media-" + UUID.randomUUID() + ".jar";
        String failure = "ADB media upload failed";
        try {
            timer.postDelayed(timeout, 8000);
            LocalAdb.upload(context, adb, path, "media.jar");
            failure = "ADB media helper unavailable";
            try (AdbStream stream = adb.open("shell:trap 'rm -f " + path + "' EXIT; chmod 400 " + path
                    + " && CLASSPATH=" + path + " app_process / MediaSnapshot 2>/dev/null")) {
                BufferedInputStream in = new BufferedInputStream(LocalAdb.reader(stream, null));
                NowPlaying previous = null;
                String reportOnly = null;
                android.util.LruCache<String, Badge> icons = new android.util.LruCache<>(12);
                while (!closed) {
                    NowPlaying sample = null;
                    if (reportOnly == null) {
                        JSONObject value = response(in);
                        timer.removeCallbacks(timeout);
                        String error = value.optString("error");
                        if ("denied".equals(error) || "helper".equals(error)) {
                            reportOnly = ("denied".equals(error) ? "MediaSession access denied" : failure)
                                    + " · " + value.optString("phase", "startup")
                                    + " · " + value.optString("kind", "unknown");
                        } else {
                            if ("empty".equals(error) || value.optString("title").isEmpty()) {
                                NowPlaying other = fallback("MediaSession returned no title");
                                if (!other.title.isEmpty() && other.app.equals(value.optString("app"))) {
                                    value.put("title", other.title);
                                    if (value.optString("artist").isEmpty()) value.put("artist", other.artist);
                                }
                                if ("empty".equals(error)) sample = other;
                            }
                            if (sample == null) sample = NowPlaying.parse(value, previous);
                        }
                    }
                    if (reportOnly != null) sample = fallback(reportOnly);
                    previous = sample;
                    if (sample.app.matches("[A-Za-z0-9_.]{1,255}")) {
                        Badge badge = icons.get(sample.app);
                        if (badge == null) {
                            publish.accept(sample);
                            timer.postDelayed(timeout, 3500);
                            stream.write(("icon " + sample.app + "\n").getBytes("US-ASCII"));
                            badge = new Badge(response(in));
                            timer.removeCallbacks(timeout);
                            icons.put(sample.app, badge);
                        }
                        sample = sample.withPlayer(badge.label, badge.icon);
                    }
                    publish.accept(sample);
                    delay(reportOnly == null ? 2000 : 3000);
                    if (closed) break;
                    if (reportOnly == null) {
                        timer.postDelayed(timeout, 5000);
                        stream.write(new byte[]{'\n'});
                    }
                }
            }
        } catch (Exception unavailable) {
            if (unavailable instanceof InterruptedException || unavailable instanceof InterruptedIOException)
                failure = "ADB media helper timed out";
            else failure += " · " + unavailable.getClass().getSimpleName();
        } finally { timer.removeCallbacks(timeout); }
        return failure;
    }

    @Override public void run() {
        if (host == null) { observe(); return; }
        // Never attach this connection to the PCM transport or use it for playback keys.
        try (java.net.Socket socket = new java.net.Socket();
             AdbConnection connection = LocalAdb.connect(context, host, socket, SharingDevices.refresh(context, host, port), true)) {
            adb = connection;
            if (!closed) observe();
        } catch (Exception unavailable) {
            if (!closed) publish.accept(NowPlaying.unavailable("Check the saved Wireless debugging port and reconnect."));
        }
    }

    private void observe() {
        String reason = monitor();
        while (!closed) {
            publish.accept(fallback(reason));
            try { delay(3000); } catch (InterruptedException done) { return; }
        }
    }
}
