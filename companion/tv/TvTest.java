package local.tablet.companion;

import static org.junit.Assert.*;
import android.graphics.Bitmap;
import android.view.View;
import android.widget.TextView;
import java.util.ArrayList;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {29, 30, 34, 35}, qualifiers = "w960dp-h540dp-land")
public class TvTest {
    private static final String DEMO = "cpy1/192.168.10.5/56432/" + "ab".repeat(32) + "/" + "f0".repeat(16);
    private static View find(View root, String text) {
        ArrayList<View> found = new ArrayList<>();
        root.findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT);
        for (View v : found)
            if (v instanceof TextView && text.contentEquals(((TextView)v).getText())) return v;
        return null;
    }

    @Test public void showsInviteOnlyWhileWaiting() throws Exception {
        try (org.robolectric.android.controller.ActivityController<TvActivity> screen =
                Robolectric.buildActivity(TvActivity.class).setup()) {
            View root = screen.get().findViewById(android.R.id.content);
            assertTrue(find(root, "Start sharing audio").isFocusable());
            assertNull(find(root, "Scan with your phone"));
            DirectAudioService.active = true;
            DirectAudioService.invitation = DEMO;
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNotNull(find(root, "Scan with your phone"));
            assertNotNull(find(root, "Stop sharing"));
            DirectAudioService.invitation = "";
            DirectAudioService.status = "Sending media audio";
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNull(find(root, "Scan with your phone"));
            assertNotNull(find(root, "Connected · No audio detected yet"));
            DirectAudioService.lastSignal = android.os.SystemClock.elapsedRealtime();
            ShadowLooper.idleMainLooper(450, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertNotNull(find(root, "Audio detected · 48 kHz stereo"));
        } finally {
            DirectAudioService.status = DirectAudioService.invitation = "";
            DirectAudioService.active = false;
            DirectAudioService.lastSignal = 0;
        }
    }

    @Test public void inviteFitsPhoneParser() throws Exception {
        assertEquals(56432, new AudioInvite(DEMO).port);
        Bitmap bitmap = TvActivity.renderCode(DEMO);
        assertEquals(bitmap.getWidth(), bitmap.getHeight());
        assertTrue(bitmap.getWidth() > 400);
    }

    @Test public void audioDetectionIgnoresNoiseAndUnusedBytes() {
        assertFalse(DirectAudioService.hasSignal(new byte[]{32,0,-32,-1,50,1}, 4));
        assertTrue(DirectAudioService.hasSignal(new byte[]{0,-128}, 2));
        assertTrue(DirectAudioService.hasSignal(new byte[]{33,0}, 2));
        assertFalse(DirectAudioService.hasSignal(new byte[1024], 1024));
    }
}
