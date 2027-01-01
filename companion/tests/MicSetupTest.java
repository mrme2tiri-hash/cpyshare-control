package local.tablet.companion;

import static org.junit.Assert.*;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.view.View;
import android.widget.EditText;
import android.widget.RadioButton;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35)
public class MicSetupTest {
    private static View find(View root, String text) {
        ArrayList<View> results = new ArrayList<>();
        root.findViewsWithText(results, text, View.FIND_VIEWS_WITH_TEXT | View.FIND_VIEWS_WITH_CONTENT_DESCRIPTION);
        for (View v : results) {
            if (v instanceof EditText && text.contentEquals(v.getContentDescription())) return v;
            if (v instanceof RadioButton && text.contentEquals(((RadioButton)v).getText())) return v;
        }
        throw new AssertionError(text);
    }

    @Test public void mixNeedsMatchingOneTimeInvite() {
        try (var controller = Robolectric.buildActivity(Activity.class).setup()) {
            AtomicReference<Intent> result = new AtomicReference<>();
            new AdbSetup(controller.get(), "192.168.10.13", 5555, true, result::set);
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            View root = dialog.getWindow().getDecorView();
            assertTrue(((RadioButton)find(root,"Media only")).isChecked());
            find(root,"ADB media + microphone").performClick();
            EditText field = (EditText)find(root,"Microphone invite");
            assertFalse(field.isSaveEnabled());
            String invite = "cpy1/192.168.10.13/33333/" + "a".repeat(64) + "/" + "f".repeat(32);
            field.setText(invite.replace(".13/",".14/"));
            dialog.getButton(-1).performClick();
            assertNull(result.get());
            field.setText(invite);
            dialog.getButton(-1).performClick();
            assertNotNull(result.get());
            assertEquals(invite,result.get().getStringExtra("micInvite"));
            assertEquals("192.168.10.13", result.get().getStringExtra("tvAddress"));
        }
    }
}
