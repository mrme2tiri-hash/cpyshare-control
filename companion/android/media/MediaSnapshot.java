import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import org.json.JSONObject;

/** One snapshot on the authorized ADB source. No persistent process or artwork URI access. */
public final class MediaSnapshot {
    private static String text(CharSequence value) {
        return value == null ? "" : value.subSequence(0, Math.min(256, value.length())).toString();
    }

    private static void snapshot() throws Exception {
        Looper.prepareMainLooper();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object main = thread.getMethod("systemMain").invoke(null);
        Context system = (Context)thread.getMethod("getSystemContext").invoke(main);
        Context shell = system.createPackageContext("com.android.shell", 0);
        MediaSessionManager manager = shell.getSystemService(MediaSessionManager.class);
        MediaController selected = null;
        for (MediaController c : manager.getActiveSessions(null)) {
            PlaybackState state = c.getPlaybackState();
            if (state == null) continue;
            if (state.getState() == PlaybackState.STATE_PLAYING) { selected = c; break; }
            if (selected == null && state.getState() == PlaybackState.STATE_PAUSED) selected = c;
        }
        if (selected == null) return;
        MediaMetadata data = selected.getMetadata();
        if (data == null) return;
        MediaDescription item = data.getDescription();
        JSONObject out = new JSONObject().put("title", text(item.getTitle())).put("artist", text(item.getSubtitle()))
                .put("duration", data.getLong(MediaMetadata.METADATA_KEY_DURATION));
        PlaybackState state = selected.getPlaybackState();
        if (state != null && state.getPosition() >= 0) {
            long pos = state.getPosition();
            if (state.getState() == PlaybackState.STATE_PLAYING && state.getLastPositionUpdateTime() > 0)
                pos += (long)((SystemClock.elapsedRealtime() - state.getLastPositionUpdateTime()) * state.getPlaybackSpeed());
            out.put("position", pos);
        }
        Bitmap art = item.getIconBitmap();
        if (art != null) {
            float scale = Math.min(1f, 128f / Math.max(art.getWidth(), art.getHeight()));
            Bitmap small = Bitmap.createScaledBitmap(art, Math.max(1, Math.round(art.getWidth()*scale)),
                    Math.max(1, Math.round(art.getHeight()*scale)), true);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (small.compress(Bitmap.CompressFormat.JPEG, 75, bytes) && bytes.size() <= 24576)
                out.put("art", Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP));
        }
        System.out.println("CPYMEDIA " + out);
    }

    public static void main(String[] args) {
        try { snapshot(); }
        catch (Exception unsupported) { /* Session access varies by device. */ }
        System.exit(0);
    }
}
