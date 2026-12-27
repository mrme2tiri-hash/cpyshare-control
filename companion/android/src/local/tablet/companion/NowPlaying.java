package local.tablet.companion;

import android.content.Context;
import android.graphics.*;
import android.util.Base64;
import com.tananaev.adblib.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONObject;

/** A user-requested snapshot. Never poll for artwork while streaming. */
final class NowPlaying {
    final Bitmap art;
    final String caption;

    private NowPlaying(String text, Bitmap image) {
        art = image;
        caption = text.isEmpty() ? "Media info unavailable on this device." : text;
    }

    private static String time(long millis) {
        return String.format(Locale.ROOT, "%d:%02d", millis / 60000, millis / 1000 % 60);
    }

    static NowPlaying parse(JSONObject value) {
        String title = value.optString("title").trim(), artist = value.optString("artist").trim();
        long pos = value.optLong("position", -1), duration = value.optLong("duration");
        String text = title + (artist.isEmpty() ? "" : "\n" + artist);
        if (pos >= 0) text += "\n" + (duration > 0 ? time(Math.min(pos, duration)) + " / " + time(duration) : time(pos));
        Bitmap art = null;
        String encoded = value.optString("art");
        if (!encoded.isEmpty() && encoded.length() <= 32768) {
            try {
                byte[] data = Base64.decode(encoded, Base64.DEFAULT);
                BitmapFactory.Options size = new BitmapFactory.Options();
                size.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, size);
                if (size.outWidth > 0 && size.outHeight > 0 && size.outWidth <= 128 && size.outHeight <= 128)
                    art = BitmapFactory.decodeByteArray(data, 0, data.length);
            } catch (IllegalArgumentException ignored) { }
        }
        return new NowPlaying(text.trim(), art);
    }

    static NowPlaying read(Context context, AdbConnection adb) {
        String path = "/data/local/tmp/cpyshare-media-" + UUID.randomUUID() + ".jar";
        try {
            LocalAdb.upload(context, adb, path, "media.jar");
            try (AdbStream stream = adb.open("shell:trap 'rm -f " + path + "' EXIT; chmod 400 " + path
                    + " && CLASSPATH=" + path + " timeout 6 app_process / MediaSnapshot 2>/dev/null")) {
                InputStream in = LocalAdb.reader(stream, null);
                byte[] buf = new byte[49152];
                int start = 0, size = 0;
                while (size < buf.length) {
                    int n = in.read(buf, size, buf.length - size);
                    if (n <= 0) break;
                    for (int i = size; i < size+n; i++) {
                        if (buf[i] != '\n') continue;
                        String line = new String(buf, start, i-start, StandardCharsets.UTF_8);
                        if (line.startsWith("CPYMEDIA ")) return parse(new JSONObject(line.substring(9)));
                        start = i+1;
                    }
                    size += n;
                }
            }
        } catch (Exception unsupported) { }
        return new NowPlaying("", null);
    }
}
