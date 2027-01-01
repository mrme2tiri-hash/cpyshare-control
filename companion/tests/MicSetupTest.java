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

    @Test public void liveMicrophoneControlsTargetExistingMedia() throws Exception {
        try (var controller = Robolectric.buildActivity(DirectAudioActivity.class).setup()) {
            DirectAudioActivity activity = controller.get();
            var sources = DirectAudioActivity.class.getDeclaredField("sources");
            sources.setAccessible(true);
            Object row = ((Object[])sources.get(activity))[0];
            var update = row.getClass().getDeclaredMethod("update", int.class, DirectAudioService.Mix.class);
            update.setAccessible(true);
            var button = row.getClass().getDeclaredField("micAction");
            button.setAccessible(true);
            android.widget.Button action = (android.widget.Button)button.get(row);
            DirectAudioService.Mix mix = new DirectAudioService.Mix();
            update.invoke(row, 0, mix);
            assertEquals(View.GONE, action.getVisibility());
            mix.direct = true;
            mix.micHost = "192.168.10.13";
            update.invoke(row, 0, mix);
            assertEquals("Add microphone", action.getText().toString());
            var spacing = (android.widget.LinearLayout.LayoutParams)action.getLayoutParams();
            assertTrue(spacing.topMargin > 0);
            assertEquals(spacing.topMargin, spacing.bottomMargin);
            action.performClick();
            Intent open = org.robolectric.Shadows.shadowOf(activity).getNextStartedService();
            assertEquals("source.openMic", open.getAction());
            assertEquals(mix.id, open.getIntExtra("source",-1));
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            EditText field = (EditText)find(dialog.getWindow().getDecorView(), "Microphone invite");
            assertFalse(field.isSaveEnabled());
            String ticket = "cpy1/192.168.10.13/33333/" + "a".repeat(64) + "/" + "f".repeat(32);
            field.setText(ticket.replace(".13/",".14/"));
            dialog.getButton(-1).performClick();
            assertTrue(dialog.isShowing());
            field.setText(ticket);
            dialog.getButton(-1).performClick();
            Intent add = org.robolectric.Shadows.shadowOf(activity).getNextStartedService();
            assertEquals("source.mic", add.getAction());
            assertEquals(ticket, add.getStringExtra("micInvite"));
            assertEquals(mix.id, add.getIntExtra("source",-1));
            mix.micPending = true;
            update.invoke(row, 0, mix);
            assertEquals("Cancel microphone", action.getText().toString());
            mix.micPending = false;
            mix.microphone = true;
            update.invoke(row, 0, mix);
            assertEquals("Remove microphone", action.getText().toString());
            action.performClick();
            Intent remove = org.robolectric.Shadows.shadowOf(activity).getNextStartedService();
            assertEquals("source.mic", remove.getAction());
            assertEquals(mix.id, remove.getIntExtra("source",-1));
            assertFalse(remove.hasExtra("micInvite"));
        }
    }

    @Test public void adbShortcutRequestsApprovalBeforeCapture() {
        try (var shortcut = Robolectric.buildActivity(MicShareActivity.class).setup()) {
            Intent intent = org.robolectric.Shadows.shadowOf(shortcut.get()).getNextStartedActivity();
            assertTrue(intent.getBooleanExtra("showMicShare", false));
            try (var sender = Robolectric.buildActivity(DirectAudioActivity.class, intent).setup()) {
                AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
                assertTrue(dialog.isShowing());
                assertEquals("Share", dialog.getButton(-1).getText().toString());
                dialog.getButton(-2).performClick();
                assertFalse(sender.get().getIntent().hasExtra("showMicShare"));
                assertNull(org.robolectric.Shadows.shadowOf(sender.get()).getNextStartedService());
            }
        }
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
