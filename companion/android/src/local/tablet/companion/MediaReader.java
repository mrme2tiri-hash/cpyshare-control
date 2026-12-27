package local.tablet.companion;

import android.content.ComponentName;
import android.content.Context;
import android.net.Uri;
import android.graphics.Bitmap;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.*;
import android.os.SystemClock;
import android.util.Base64;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;

/** Runs only on the sharing device, either as the authorized ADB helper or the opted-in sender. */
public final class MediaReader {
    private static String text(CharSequence value) {
        return value == null ? "" : value.subSequence(0, Math.min(256, value.length())).toString().trim();
    }

    private static int rank(PlaybackState state) {
        if (state == null) return 0;
        switch (state.getState()) {
            case PlaybackState.STATE_PLAYING: return 4;
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_CONNECTING: return 3;
            case PlaybackState.STATE_PAUSED: return 2;
            default: return 1;
        }
    }

    public static JSONObject read(MediaSessionManager manager, ComponentName listener) throws Exception {
        return read(manager, listener, null);
    }

    private static String cachedKey, cachedArt;
    private static long cachedAt;
    // Only the active player's own exported, readable content provider. Never fetch network or file URLs.
    private static Bitmap thumbnailString(Context context, String player, String uri) {
        return uri == null ? null : thumbnail(context, player, Uri.parse(uri));
    }

    static Bitmap thumbnail(Context shell, String player, Uri uri) {
        if (shell == null || uri == null || !"content".equals(uri.getScheme())
                || uri.getAuthority() == null || uri.getAuthority().contains("@")) return null;
        try {
            android.content.pm.ProviderInfo provider = shell.getPackageManager().resolveContentProvider(uri.getAuthority(), 0);
            if (provider == null || !provider.exported || !player.equals(provider.packageName)
                    || provider.readPermission != null || provider.pathPermissions != null) return null;
            return shell.getContentResolver().loadThumbnail(uri, new android.util.Size(128, 128), null);
        } catch (Exception unavailable) { return null; }
    }

    private static MediaController active(MediaSessionManager manager, ComponentName listener) {
        MediaController selected = null;
        PlaybackState state = null;
        for (MediaController c : manager.getActiveSessions(listener)) {
            if ("local.tablet.companion".equals(c.getPackageName())) continue;
            PlaybackState candidate = c.getPlaybackState();
            // The system supplies priority order. Prefer a playing session to a stale paused one.
            if (selected == null || rank(candidate) > rank(state)) {
                selected = c;
                state = candidate;
            }
        }
        return selected;
    }

    public static long action(int command) {
        switch (command) {
            case 'p': return PlaybackState.ACTION_PLAY;
            case 's': return PlaybackState.ACTION_PAUSE;
            case 'b': return PlaybackState.ACTION_SKIP_TO_PREVIOUS;
            case 'n': return PlaybackState.ACTION_SKIP_TO_NEXT;
            case 'r': return PlaybackState.ACTION_REWIND;
            case 'f': return PlaybackState.ACTION_FAST_FORWARD;
            default: return 0;
        }
    }

    // Only address the app that supplied the displayed snapshot. A session
    // change between pressing a key and dispatch must not control a different app.
    public static boolean dispatch(MediaSessionManager manager, String app, int command) {
        MediaController player = active(manager, null);
        if (player == null || !player.getPackageName().equals(app)) return false;
        MediaController.TransportControls controls = player.getTransportControls();
        switch (command) {
            case 'p': controls.play(); break;
            case 's': controls.pause(); break;
            case 'b': controls.skipToPrevious(); break;
            case 'n': controls.skipToNext(); break;
            case 'r': controls.rewind(); break;
            case 'f': controls.fastForward(); break;
            default: return false;
        }
        return true;
    }

    public static JSONObject read(MediaSessionManager manager, ComponentName listener, Context shell) throws Exception {
        MediaController selected = active(manager, listener);
        if (selected == null) return new JSONObject().put("error", "empty");
        JSONObject out = new JSONObject().put("app", text(selected.getPackageName()));
        PlaybackState state = selected.getPlaybackState();
        if (state != null) {
            out.put("state", state.getState());
            out.put("actions", state.getActions());
            float speed = state.getState() == PlaybackState.STATE_PLAYING ? state.getPlaybackSpeed() : 0f;
            if (!Float.isFinite(speed)) speed = 0f;
            out.put("speed", speed);
            long pos = state.getPosition();
            if (pos >= 0) {
                if (state.getLastPositionUpdateTime() > 0)
                    pos += (long)(Math.max(0, SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime()) * speed);
                out.put("position", Math.max(0, pos));
            }
        }
        MediaMetadata data = selected.getMetadata();
        if (data == null) return out;
        MediaDescription item = data.getDescription();
        String title = text(data.getText(MediaMetadata.METADATA_KEY_TITLE));
        String artist = text(data.getText(MediaMetadata.METADATA_KEY_ARTIST));
        out.put("title", title.isEmpty() ? text(item.getTitle()) : title);
        out.put("artist", artist.isEmpty() ? text(item.getSubtitle()) : artist);
        out.put("duration", data.getLong(MediaMetadata.METADATA_KEY_DURATION));
        String key = new org.json.JSONArray().put(selected.getPackageName()).put(item.getMediaId())
                .put(out.optString("title")).put(out.optString("artist")).put(out.optLong("duration"))
                .put(String.valueOf(item.getIconUri())).toString();
        if (shell != null && !out.optString("title").isEmpty() && key.equals(cachedKey)
                && SystemClock.elapsedRealtime() - cachedAt < 5000)
            return out.put("art", cachedArt);
        cachedKey = cachedArt = null;
        try {
            Bitmap art = data.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (art == null) art = data.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (art == null) art = item.getIconBitmap();
            if (art == null) {
                art = thumbnail(shell, selected.getPackageName(), item.getIconUri());
            }
            if (art == null) art = thumbnailString(shell, selected.getPackageName(),
                    data.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI));
            if (art == null) art = thumbnailString(shell, selected.getPackageName(),
                    data.getString(MediaMetadata.METADATA_KEY_ART_URI));
            if (art == null) {
                boolean uri = item.getIconUri() != null || data.containsKey(MediaMetadata.METADATA_KEY_ART_URI)
                        || data.containsKey(MediaMetadata.METADATA_KEY_ALBUM_ART_URI);
                out.put("artStatus", uri ? "Artwork link only" : "No embedded artwork");
            }
            if (art != null) {
                float scale = Math.min(1f, 320f / Math.max(art.getWidth(), art.getHeight()));
                Bitmap small = Bitmap.createScaledBitmap(art, Math.max(1, Math.round(art.getWidth()*scale)),
                        Math.max(1, Math.round(art.getHeight()*scale)), true);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                boolean encoded = small.compress(Bitmap.CompressFormat.JPEG, 82, bytes);
                if (bytes.size() > 32768) {
                    bytes.reset();
                    encoded = small.compress(Bitmap.CompressFormat.JPEG, 55, bytes);
                }
                if (encoded && bytes.size() <= 32768) {
                    cachedArt = Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP);
                    cachedAt = SystemClock.elapsedRealtime();
                    cachedKey = key;
                    out.put("art", cachedArt);
                } else out.put("artStatus", "Thumbnail encoding failed");
            }
        } catch (RuntimeException ignored) { out.put("artStatus", "Artwork unavailable"); }
        return out;
    }
}
