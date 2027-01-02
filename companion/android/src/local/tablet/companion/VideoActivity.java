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
    private static final int OVERLAY = 74, APP_INFO = 75;

    boolean supportsFloating() {
        return "local.tablet.companion.alpha".equals(getPackageName()) && !DirectAudioActivity.isTV(this);
    }

    void floatPreview() {
        if (!supportsFloating() || preview == null || preview.floating() || isFinishing()) return;
        if (!android.provider.Settings.canDrawOverlays(this)) {
            showOverlayGuide(android.os.Build.VERSION.SDK_INT >= 33);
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

    private static final String OVERLAY_PATH = "Open Settings → Apps → Special app access → Display over other apps. "
            + "Choose cpyshare Alpha and turn on Allow display over other apps. "
            + "If the menu differs, search Settings for “draw over other apps” or “appear on top”.";
    private static final String RESTRICTED_PATH = "If Android blocks the switch and you trust this build, "
            + "hold the cpyshare Alpha app icon, tap App info → ⋮ → Allow restricted settings, "
            + "then retry the switch. This option only appears on some devices.";

    private void manualOverlayGuide() {
        if (isFinishing() || isDestroyed()) return;
        new AppDialog(this).setTitle("Enable the floating window manually")
                .setMessage(OVERLAY_PATH + "\n\n" + RESTRICTED_PATH
                        + "\n\nReturn here and tap Check permission. You can still use standard PiP without this permission.")
                .setPositiveButton("Check permission", (dialog, which) -> {
                    if (android.provider.Settings.canDrawOverlays(this)) floatPreview();
                    else manualOverlayGuide();
                }).setNegativeButton("Cancel", null).show();
    }

    private void showOverlayGuide(boolean restrictions) {
        AppDialog dialog = new AppDialog(this);
        if (restrictions) {
            dialog.setTitle("Allow restricted settings")
                    .setMessage(RESTRICTED_PATH + "\n\nIf the switch is available, tap Skip.")
                    .setPositiveButton("App info", (d, i) -> openSettings(APP_INFO))
                    .setNeutralButton("Skip", (d, i) -> showOverlayGuide(false));
        } else {
            dialog.setTitle("Display over other apps")
                    .setMessage("Select cpyshare Alpha and enable Display over other apps. Return here to float the video.\n\nIf the shortcut fails, follow these steps.\n" + OVERLAY_PATH)
                    .setPositiveButton("Open settings", (d, i) -> openSettings(OVERLAY));
        }
        dialog.setNegativeButton("Cancel", null).show();
    }

    private void openSettings(int step) {
        requestingOverlay = true;
        String action = step == APP_INFO ? android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS
                : android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION;
        try {
            startActivityForResult(new Intent(action, android.net.Uri.parse("package:" + getPackageName())), step);
        } catch (RuntimeException unavailable) {
            requestingOverlay = false;
            manualOverlayGuide();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != OVERLAY && request != APP_INFO) return;
        requestingOverlay = false;
        if (android.provider.Settings.canDrawOverlays(this)) getWindow().getDecorView().post(this::floatPreview);
        else if (request == APP_INFO) showOverlayGuide(false);
        else manualOverlayGuide();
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
