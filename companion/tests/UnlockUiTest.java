package local.tablet.companion;

import static org.junit.Assert.*;
import android.app.Activity;
import java.util.concurrent.TimeUnit;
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
        static volatile String initial;
        static volatile int requests;
        @Implementation protected String request(int key, android.content.Context context) {
            requests++;
            if (key == 1) return initial;
            if (key == 2) return "unknown";
            throw new AssertionError(key);
        }
        @Implementation protected String request(int key) {
            return key == 127 ? "locked" : "ok";
        }
    }

    private void awaitUi(ManualKeys keys, String fieldName) throws Exception {
        var field = ManualKeys.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        for (int i = 0; i < 100 && !field.getBoolean(keys); i++) {
            Thread.sleep(10);
            ShadowLooper.idleMainLooper();
        }
        assertTrue(field.getBoolean(keys));
    }

    @Test public void automaticRecoveryIsBounded() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            for (String initial : new String[]{"timeout", "blocked", "unknown", "ready"}) {
                Channel.initial = initial;
                Channel.requests = 0;
                ManualKeys keys = new ManualKeys(controller.get(), new DirectKeys(null));
                try {
                    boolean confirmed = initial.equals("ready");
                    awaitUi(keys, confirmed ? "ready" : "retryPending");
                    var field = ManualKeys.class.getDeclaredField("pad");
                    field.setAccessible(true);
                    LinearLayout pad = (LinearLayout)field.get(keys);
                    assertEquals(confirmed || initial.equals("unknown") ? 5 : 0, pad.getChildCount());
                    assertEquals(1, Channel.requests);
                    ShadowLooper.idleMainLooper(4600, TimeUnit.MILLISECONDS);
                    awaitUi(keys, "ready");
                    assertEquals(5, pad.getChildCount());
                    ShadowLooper.idleMainLooper(6000, TimeUnit.MILLISECONDS);
                    assertEquals(confirmed ? 1 : 2, Channel.requests);
                } finally {
                    keys.close();
                }
            }
        }
    }

    @Test public void closingCancelsRecovery() throws Exception {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            Channel.initial = "unknown";
            Channel.requests = 0;
            ManualKeys keys = new ManualKeys(controller.get(), new DirectKeys(null));
            awaitUi(keys, "retryPending");
            keys.close();
            ShadowLooper.idleMainLooper(6000, TimeUnit.MILLISECONDS);
            assertEquals(1, Channel.requests);
        }
    }
}
