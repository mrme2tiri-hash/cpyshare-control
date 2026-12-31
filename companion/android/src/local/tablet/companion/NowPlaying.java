package local.tablet.companion;

import android.graphics.*;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.util.Base64;
import java.util.*;
import java.util.regex.*;
import org.json.*;

/** One source sample, anchored to the receiver's monotonic clock. */
final class NowPlaying {
    final String title, artist, app, diagnostic;
    private final String origin;
    final Bitmap art;
    final String label;
    final boolean artwork;
    final long duration, position, sampled = SystemClock.elapsedRealtime();
    final int state;
    final float speed;

    private static String text(JSONObject value, String key) {
        String s = value.optString(key).replace('\n', ' ').replace('\r', ' ').trim();
        return s.substring(0, Math.min(256, s.length()));
    }

    private NowPlaying(JSONObject value, Bitmap image, String detail) {
        title = text(value, "title");
        artist = text(value, "artist");
        app = text(value, "app");
        duration = value.optLong("duration") > 0 ? value.optLong("duration") : -1;
        position = Math.max(-1, value.optLong("position", -1));
        int code = value.optInt("state");
        state = code >= 0 && code <= PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM ? code : 0;
        double rate = value.optDouble("speed", 1);
        speed = state != PlaybackState.STATE_PLAYING ? 0 : (float)(rate >= 0 && rate <= 32 ? rate : 1);
        artwork = image != null;
        label = PlayerBadge.name(app);
        art = artwork ? image : PlayerBadge.draw(app);
        origin = detail;
        diagnostic = detail + (artwork ? "" : " · " + (label.isEmpty() ? PlayerBadge.category(app) : label) + " badge");
    }

    private NowPlaying(NowPlaying sample, String player, Bitmap icon, String prefix) {
        this(sample, player, icon, prefix, sample.duration, sample.currentPosition());
    }

    private NowPlaying(NowPlaying sample, String player, Bitmap icon, String prefix, long length, long offset) {
        title = sample.title;
        artist = sample.artist;
        app = sample.app;
        duration = length;
        position = offset;
        state = sample.state;
        speed = sample.speed;
        artwork = sample.artwork;
        label = player.isEmpty() ? sample.label : player;
        art = artwork || icon == null ? sample.art : icon;
        origin = prefix + sample.origin;
        diagnostic = !artwork && icon != null
                ? origin + " · App icon"
                : prefix + sample.diagnostic;
    }

    // One instance per connected peer. A partial update must never extend its own grace period.
    static final class Timeline {
        private NowPlaying prior;
        private long durationAt, positionAt;
        private int reported = -1;

        NowPlaying merge(NowPlaying sample) {
            long now = SystemClock.elapsedRealtime();
            long length = sample.duration, offset = sample.currentPosition();
            boolean same = prior != null && !sample.title.isEmpty() && sample.title.equals(prior.title)
                    && sample.app.equals(prior.app) && sample.artist.equals(prior.artist)
                    && (length < 0 || prior.duration < 0 || length == prior.duration)
                    && (prior.duration < 0 || offset <= prior.duration);
            if (same) {
                if (length < 0 && now - durationAt <= 30000) length = prior.duration;
                if (offset < 0 && now - positionAt <= 5000 && sample.state != PlaybackState.STATE_STOPPED)
                    offset = prior.currentPosition();
            }
            if (sample.duration > 0) durationAt = now;
            if (sample.position >= 0) positionAt = now;
            reported = (sample.duration > 0 ? 2 : 0) | (sample.position >= 0 ? 1 : 0);
            prior = length == sample.duration && (sample.position >= 0 || offset < 0) ? sample
                    : new NowPlaying(sample, "", null, "", length, offset);
            return prior;
        }

        int reported() { return reported; }
    }

    String timing() {
        return "positionMs=" + currentPosition() + " durationMs=" + duration + " speed=" + speed
                + " ageMs=" + (SystemClock.elapsedRealtime() - sampled);
    }

    NowPlaying transport(String prefix) {
        return new NowPlaying(this, "", null, prefix);
    }

    NowPlaying withPlayer(String player, Bitmap icon) {
        return new NowPlaying(this, player, icon, "");
    }

    static NowPlaying unavailable(String reason) {
        return new NowPlaying(new JSONObject(), null, reason);
    }

    long currentPosition() {
        if (position < 0) return -1;
        long pos = position + (long)((SystemClock.elapsedRealtime() - sampled) * speed);
        return duration > 0 ? Math.min(duration, pos) : pos;
    }

    private static String time(long millis) {
        return String.format(Locale.ROOT, "%d:%02d", millis / 60000, millis / 1000 % 60);
    }

    String caption() {
        String name = title.isEmpty() ? (label.isEmpty() ? app : label) : title;
        if (!artist.isEmpty()) name += (name.isEmpty() ? "" : " · ") + artist;
        if (!title.isEmpty() && !label.isEmpty() && !title.equals(label)) name += " · " + label;
        String status;
        switch (state) {
            case PlaybackState.STATE_PLAYING: status = "Playing"; break;
            case PlaybackState.STATE_PAUSED: status = "Paused"; break;
            case PlaybackState.STATE_STOPPED: status = "Stopped"; break;
            case PlaybackState.STATE_BUFFERING: status = "Buffering"; break;
            case PlaybackState.STATE_CONNECTING: status = "Connecting"; break;
            default: status = "";
        }
        if (position >= 0) status += (status.isEmpty() ? "" : " · ") + time(currentPosition());
        if (duration > 0) status += position >= 0 ? " / " + time(duration) : " · " + time(duration);
        if (name.isEmpty() && status.isEmpty()) return diagnostic;
        return name + (name.isEmpty() || status.isEmpty() ? "" : "\n") + status;
    }

    boolean samePlayback(NowPlaying other) {
        return other != null && state == other.state && speed == other.speed && duration == other.duration
                && title.equals(other.title) && artist.equals(other.artist) && app.equals(other.app) && label.equals(other.label)
                && diagnostic.equals(other.diagnostic) && (art == other.art || art != null && other.art != null && art.sameAs(other.art))
                && (position < 0 ? other.position < 0 : other.position >= 0
                    && Math.abs(currentPosition() - other.currentPosition()) < 750);
    }

    static Bitmap decode(String encoded) {
        Bitmap art = null;
        if (!encoded.isEmpty() && encoded.length() <= 43692) {
            try {
                byte[] data = Base64.decode(encoded, Base64.DEFAULT);
                BitmapFactory.Options size = new BitmapFactory.Options();
                size.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, size);
                if (size.outWidth > 0 && size.outHeight > 0 && size.outWidth <= 320 && size.outHeight <= 320)
                    art = BitmapFactory.decodeByteArray(data, 0, data.length);
            } catch (IllegalArgumentException ignored) { }
        }
        return art;
    }

    static NowPlaying parse(JSONObject value, NowPlaying previous) {
        switch (value.optString("error")) {
            case "denied": return unavailable("Source denied media access.");
            case "empty": return unavailable("No active media session on the sharing device.");
            case "disabled": return unavailable("Media sharing is off on the sender.");
            case "bridge": return unavailable("PC bridge could not read the source media session.");
            case "helper": return unavailable("The sharing device could not read media information.");
        }
        String encoded = value.optString("art");
        Bitmap art = value.optBoolean("sameArt") && previous != null && previous.artwork
                && previous.app.equals(text(value, "app")) ? previous.art : decode(encoded);
        String origin = value.optString("title").isEmpty() ? "The player did not publish a title." : "MediaSession";
        return new NowPlaying(value, art, origin + " · " + (art != null ? "Artwork received"
                : encoded.isEmpty() ? text(value, "artStatus") : "Artwork decoding failed"));
    }

    private static final Pattern FIELD = Pattern.compile("\\b(state|position|updated|speed|duration)\\s*=\\s*(?:[A-Z_]+\\()?(-?[0-9.]+)");
    private static final Pattern PACKAGE = Pattern.compile("(?m)^\\s*package(?:Name)?=([^\\s,]+)");
    private static String clean(String s) { return "null".equals(s.trim()) ? "" : s.trim(); }

    // Only read current session records. Never use historical media-key logs or mix separate players.
    static NowPlaying dump(String raw, String reason) {
        if (raw.contains("Permission Denial") || raw.contains("Permission denied"))
            return unavailable("Sharing device denied ADB access to media sessions.");
        JSONObject best = null;
        int highest = -1;
        for (String section : raw.split("(?m)(?=^[ \\t]*package(?:Name)?=)")) {
            Matcher pkg = PACKAGE.matcher(section);
            if (!pkg.find() || "local.tablet.companion".equals(pkg.group(1))
                    || section.contains("active=false")) continue;
            try {
                JSONObject v = new JSONObject().put("app", pkg.group(1));
                for (String row : section.split("\\n")) {
                    String line = row.trim();
                    if (line.startsWith("state=PlaybackState") || line.startsWith("duration=")) {
                        Matcher fields = FIELD.matcher(line);
                        while (fields.find()) {
                            if (fields.group(1).equals("position") && v.has("position")) continue;
                            v.put(fields.group(1), Double.parseDouble(fields.group(2)));
                        }
                    } else if (line.startsWith("metadata:") && line.contains("description=")) {
                        String[] parts = line.substring(line.indexOf("description=")+12).split(", ", 3);
                        v.put("title", clean(parts[0]));
                        if (parts.length > 1) v.put("artist", clean(parts[1]));
                    }
                }
                int state = v.optInt("state");
                int rank = state == 3 ? 4 : state == 6 ? 3 : state == 2 ? 2 : 1;
                if (rank > highest && (state != 0 || !v.optString("title").isEmpty())) {
                    highest = rank;
                    best = v;
                }
            } catch (JSONException | NumberFormatException badRecord) { /* Try the next session. */ }
        }
        if (best == null) return unavailable(reason + " · No readable media session.");
        // updated is the source uptime, not the listener's uptime.
        Matcher clock = Pattern.compile("uptime=([0-9.]+)").matcher(raw);
        if (best.optInt("state") == 3 && best.optLong("position", -1) >= 0
                && best.optLong("updated") > 0 && clock.find()) {
            try {
                long delta = (long)(Double.parseDouble(clock.group(1))*1000) - best.optLong("updated");
                if (delta > 0) best.put("position", best.optLong("position") + (long)(delta * best.optDouble("speed", 1)));
            } catch (JSONException | NumberFormatException ignored) { }
        }
        return new NowPlaying(best, null, reason + " · Using dumpsys media_session (text only)");
    }
}
