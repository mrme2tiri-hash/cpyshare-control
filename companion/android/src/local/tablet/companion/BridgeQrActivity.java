package local.tablet.companion;

import android.app.Activity;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

/** Display a one-time invitation supplied by the authorized PC. Never start capture here. */
public final class BridgeQrActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        String code = getIntent().getStringExtra("invite");
        getIntent().removeExtra("invite");
        if (code == null || code.length() > 160 || state != null) { finish(); return; }
        try {
            AudioInvite invite = new AudioInvite(code);
            if (invite.minutes != 0) { finish(); return; }
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            LinearLayout body = new LinearLayout(this);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setGravity(Gravity.CENTER);
            body.setBackgroundColor(0xff0e1621);
            body.setPadding(32,32,32,32);
            TextView title = new TextView(this);
            title.setText("PC audio bridge  ·  " + invite.address.getHostAddress()
                    + "\nOn the listening device, open Audio streaming → Listen and scan this private code."
                    + (invite.enroll ? "\nOnly pair your own device. Access lasts until revoked." : ""));
            title.setGravity(Gravity.CENTER);
            title.setTextSize(18);
            title.setTextColor(0xffffffff);
            body.addView(title);
            ImageView image = new ImageView(this);
            image.setImageBitmap(ScanActivity.renderCode(code));
            new QrZoom(this, image);
            body.addView(image, new LinearLayout.LayoutParams(-1, 0, 1));
            Button close = new Button(this);
            close.setText("Close · Code expires in 2 minutes");
            close.setOnClickListener(v -> finish());
            body.addView(close);
            setContentView(body);
            if (DirectAudioActivity.isTV(this)) AppDialog.navigation(body, true);
            close.requestFocus();
            body.postDelayed(this::finish, 120000);
        } catch (java.io.IOException invalid) { finish(); }
    }
}
