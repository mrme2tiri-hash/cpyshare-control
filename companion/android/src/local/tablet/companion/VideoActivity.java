package local.tablet.companion;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Bundle;
import android.util.Rational;
import android.widget.Toast;

/** Separate task so returning to audio controls doesn't replace the viewer. */
public final class VideoActivity extends Activity {
    private FullPreview preview;
    private boolean pip, returnToControls, openAudio, requestingOverlay;
    private static final int OVERLAY = 74;

    boolean supportsFloating() {
        return "local.tablet.companion.alpha".equals(getPackageName()) && !DirectAudioActivity.isTV(this);
    }

    void floatPreview() {
        if (!supportsFloating() || preview == null || preview.floating() || isFinishing()) return;
        if (!android.provider.Settings.canDrawOverlays(this)) {
            new AppDialog(this).setTitle("Floating window")
                    .setMessage("Allow cpyshare Alpha to display over other apps. Drag the dots to move, use the lower bar to resize, and tap the touch icon to control a supported device. Native PiP works without this permission.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Open settings", (d, i) -> {
                        requestingOverlay = true;
                        try {
                            startActivityForResult(new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:" + getPackageName())), OVERLAY);
                        } catch (RuntimeException unavailable) {
                            requestingOverlay = false;
                            Toast.makeText(this, "Overlay settings unavailable. Try PiP.", Toast.LENGTH_SHORT).show();
                        }
                    }).show();
            return;
        }
        if (!preview.floatVideo(this)) {
            Toast.makeText(this, "Could not float the preview. Check that video is playing.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!moveTaskToBack(true)) {
            preview.fullscreen();
            preview.background(false);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != OVERLAY) return;
        requestingOverlay = false;
        if (android.provider.Settings.canDrawOverlays(this)) getWindow().getDecorView().post(this::floatPreview);
        else Toast.makeText(this, "Floating window needs display over other apps permission.", Toast.LENGTH_SHORT).show();
    }

    void restoreViewer() {
        if (isFinishing() || isDestroyed()) return;
        startActivity(new Intent(this, VideoActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override public void onConfigurationChanged(Configuration config) {
        super.onConfigurationChanged(config);
        if (preview != null) preview.displayChanged();
    }
    private final Runnable stop = () -> { if (!isFinishing() && !isDestroyed()) finishAndRemoveTask(); };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 73);
        if (!getIntent().hasExtra("tvAddress") || state != null) { finishAndRemoveTask(); return; }
        if (DirectAudioActivity.isTV(this))
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        pip = getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
        getWindow().getDecorView().setSystemUiVisibility(5894);
        getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0xff000000));
        VideoService.stopViewer = stop;
        try {
            startForegroundService(new Intent(this, VideoService.class));
        } catch (RuntimeException error) {
            Toast.makeText(this, "Android blocked background video.", Toast.LENGTH_LONG).show();
            finishAndRemoveTask();
            return;
        }
        preview = new FullPreview(this, new DirectVideo(getApplicationContext(), getIntent()), stop);
    }

    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        return (preview != null && preview.remote(event)) || super.dispatchKeyEvent(event);
    }

    void aspect(int w, int h) {
        if (!pip || w <= 0 || h <= 0) return;
        int ratio = Math.max(420, Math.min(2380, w * 1000 / h));
        try {
            setPictureInPictureParams(new PictureInPictureParams.Builder()
                    .setAspectRatio(new Rational(ratio, 1000)).build());
        } catch (RuntimeException unsupported) { pip = false; }
    }

    @Override protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        enterPreview(false);
    }

    boolean supportsPip() { return pip; }

    void enterPreview(boolean manual) { enterPreview(manual, false); }

    void enterPreview(boolean manual, boolean audio) {
        if (preview == null || !pip || isFinishing() || isInPictureInPictureMode()) return;
        if (returnToControls || requestingOverlay || preview.floating()) return;
        openAudio = audio;
        returnToControls = manual;
        preview.background(true);
        try { if (enterPictureInPictureMode(new PictureInPictureParams.Builder().build())) return; }
        catch (RuntimeException ignored) { /* Notification still returns to the viewer. */ }
        returnToControls = false;
        if (manual) {
            preview.background(false);
            Toast.makeText(this, "Allow picture-in-picture in Android settings.", Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onPause() {
        if (preview != null) preview.background(true);
        super.onPause();
    }

    @Override protected void onResume() {
        super.onResume();
        if (preview != null && preview.floating()) preview.fullscreen();
        if (preview != null) preview.background(isInPictureInPictureMode());
    }

    @Override public void onPictureInPictureModeChanged(boolean small, Configuration config) {
        super.onPictureInPictureModeChanged(small, config);
        if (preview != null) preview.background(small || !hasWindowFocus());
        boolean restore = small && returnToControls;
        returnToControls = false;
        if (restore && !isFinishing()) {
            // The viewer has a separate task. Manual PiP should reveal the
            // controls task, whereas Home must leave the launcher visible.
            startActivity(new Intent(this, openAudio ? DirectAudioActivity.class : MainActivity.class)
                    .putExtra("pcControls", true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT));
        }
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused && preview != null && !preview.floating() && !isInPictureInPictureMode()) preview.background(false);
    }

    @Override protected void onDestroy() {
        if (VideoService.stopViewer == stop) {
            VideoService.stopViewer = null;
            stopService(new Intent(this, VideoService.class));
        }
        if (preview != null) preview.dismiss();
        super.onDestroy();
    }
}
