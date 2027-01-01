package local.tablet.companion;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;

/** Shell-only shortcut. Capture still requires explicit approval on the sender. */
public final class MicShareActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        if (state == null) startActivity(new Intent(this, DirectAudioActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                .putExtra("showMicShare", true));
        finish();
    }
}
