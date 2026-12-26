package local.tablet.companion;

import static org.junit.Assert.*;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.view.*;
import android.widget.*;
import java.util.ArrayList;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {29, 30, 34, 35})
public class UnifiedTest {
    private static final String DEMO = "cpy1/192.168.10.5/56432/" + "ab".repeat(32) + "/" + "f0".repeat(16);
    private static View find(View root, String text) {
        ArrayList<View> found = new ArrayList<>();
        root.findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT);
        for (View v : found)
            if (v instanceof TextView && text.contentEquals(((TextView)v).getText())) return v;
        return null;
    }

    @Test public void termuxGuideIsManualAndDoesNotStartStreaming() {
        if (android.os.Build.VERSION.SDK_INT >= 33)
            Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS);
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            find(view.findViewById(android.R.id.content), "Fire TV audio via Termux").performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            View body = dialog.getWindow().getDecorView();
            assertNotNull(find(body, "Copy audio-only script"));
            find(body, "Copy setup command").performClick();
            CharSequence copied = view.getSystemService(ClipboardManager.class).getPrimaryClip().getItemAt(0).getText();
            assertTrue(copied.toString().contains("pkg install android-tools pulseaudio scrcpy"));
            assertFalse(DirectAudioService.active);
            assertNull(Shadows.shadowOf(view).getNextStartedActivity());
            dialog.dismiss();
        }
    }

    @Test public void cameraFillsOnlyValidInvitesWithoutStartingAudio() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        assertFalse(DirectAudioActivity.simple(c));
        Shadows.shadowOf(c.getPackageManager()).setSystemFeature(PackageManager.FEATURE_CAMERA_ANY, true);
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity view = screen.get();
            java.lang.reflect.Field field = DirectAudioActivity.class.getDeclaredField("invitation");
            field.setAccessible(true);
            EditText input = (EditText)field.get(view);
            View camera = ((ViewGroup)input.getParent()).getChildAt(1);
            assertTrue(camera.isShown());
            view.onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", "https://example.com"));
            assertEquals("", input.getText().toString());
            view.onActivityResult(25, Activity.RESULT_OK, new Intent().putExtra("invite", DEMO));
            assertEquals(DEMO, input.getText().toString());
            assertFalse(DirectAudioService.active);
        }
    }

    @Test public void qrRoundTrip() throws Exception {
        Bitmap bitmap = ScanActivity.renderCode(DEMO);
        int size = bitmap.getWidth();
        int[] pixels = new int[size * size];
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size);
        byte[] luma = new byte[pixels.length];
        for (int i=0; i<pixels.length; i++) luma[i]=(byte)pixels[i];
        assertEquals(DEMO, ScanActivity.decode(luma, size, size));
        assertNull(ScanActivity.decode(new byte[size*size], size, size));
    }

    @Test public void tvDefaultAndRememberedMode() {
        Context c = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(c.getPackageManager()).setSystemFeature("amazon.hardware.fire_tv", true);
        assertTrue(DirectAudioActivity.simple(c));
        try (ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup()) {
            assertTrue(main.get().isFinishing());
            assertEquals(DirectAudioActivity.class.getName(),
                    Shadows.shadowOf(main.get()).getNextStartedActivity().getComponent().getClassName());
        }
        DirectAudioActivity.setSimple(c, false);
        assertFalse(DirectAudioActivity.simple(c));
        try (ActivityController<MainActivity> main = Robolectric.buildActivity(MainActivity.class).setup()) {
            assertFalse(main.get().isFinishing());
            find(main.get().findViewById(android.R.id.content), "Switch to Simple mode").performClick();
            assertTrue(DirectAudioActivity.simple(c));
        }
    }

    @Test @Config(qualifiers="w960dp-h540dp-land-television")
    public void tvStatusAndControls() {
        try (ActivityController<DirectAudioActivity> screen = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertTrue(find(root, "Start sharing audio").isFocusable());
            assertNotNull(find(root, "Advanced"));
            DirectAudioService.active = true;
            DirectAudioService.invitation = DEMO;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNotNull(find(root, "Copy one-time invite"));
            assertNotNull(find(root, "Stop direct audio"));
            DirectAudioService.invitation = "";
            DirectAudioService.status = "Sending media audio";
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNull(find(root, "Copy one-time invite"));
            assertNull(find(root, "Listen"));
        } finally {
            DirectAudioService.status = DirectAudioService.invitation = "";
            DirectAudioService.active = false;
        }
    }

    @Test public void audioDetectionIgnoresNoiseAndUnusedBytes() {
        assertFalse(DirectAudioService.hasSignal(new byte[]{32,0,-32,-1,50,1}, 4));
        assertTrue(DirectAudioService.hasSignal(new byte[]{0,-128}, 2));
        assertTrue(DirectAudioService.hasSignal(new byte[]{33,0}, 2));
        assertFalse(DirectAudioService.hasSignal(new byte[1024], 1024));
    }
}
