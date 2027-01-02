package local.tablet.companion;

import static org.junit.Assert.*;
import android.app.Activity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowLooper;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 35, shadows = UnlockUiTest.Channel.class)
public class UnlockUiTest {
    @Implements(value = DirectKeys.class, isInAndroidSdk = false)
    public static class Channel {
        static volatile String reply;
        @Implementation protected String request(int key, android.content.Context context) {
            assertEquals(1, key);
            return reply;
        }
    }

    private void awaitRows(LinearLayout pad, int rows) throws Exception {
        for (int i = 0; i < 50 && pad.getChildCount() == 0; i++) {
            Thread.sleep(10);
            ShadowLooper.idleMainLooper();
        }
        assertEquals(rows, pad.getChildCount());
    }

    @Test public void timeoutAndManualConfirmation() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Channel.reply = "timeout";
            ManualKeys keys = new ManualKeys(controller.get(), new DirectKeys(null));
            try {
                var field = ManualKeys.class.getDeclaredField("pad");
                field.setAccessible(true);
                LinearLayout pad = (LinearLayout)field.get(keys);
                awaitRows(pad, 1);
                Channel.reply = "unknown";
                ((ViewGroup)pad.getChildAt(0)).getChildAt(0).performClick();
                awaitRows(pad, 2);
                ((ViewGroup)pad.getChildAt(0)).getChildAt(0).performClick();
                assertEquals(5, pad.getChildCount());
            } finally {
                keys.close();
            }
        }
    }
}
