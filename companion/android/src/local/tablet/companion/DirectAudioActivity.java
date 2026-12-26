package local.tablet.companion;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.media.projection.*;
import android.os.*;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.IOException;

public final class DirectAudioActivity extends Activity {
    private static final int CAPTURE = 21, RECORD = 22;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status;
    private EditText invitation;
    private Button send, copy, receive, stop;

    private TextView text(LinearLayout parent, String message, int size) {
        TextView view = new TextView(this);
        view.setText(message);
        view.setTextSize(size);
        view.setPadding(0, 20, 0, 18);
        parent.addView(view);
        return view;
    }

    private Button button(LinearLayout parent, String caption, View.OnClickListener action) {
        Button b = new Button(this);
        b.setText(caption);
        b.setAllCaps(false);
        b.setOnClickListener(action);
        parent.addView(b, -1, -2);
        return b;
    }

    @Override public void onCreate(Bundle bundle) {
        int theme = getSharedPreferences("appearance", MODE_PRIVATE).getInt("theme", 0);
        boolean dark = theme == 2 || (theme == 0 && (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
        setTheme(dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(bundle);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(dark ? Color.rgb(14,22,33) : Color.rgb(244,246,251));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        int gap = Math.round(20 * getResources().getDisplayMetrics().density);
        body.setPadding(gap,gap,gap,gap);
        scroll.addView(body);
        button(body, "‹  Back to cpyshare control", v -> finish());
        text(body, "Direct audio", 26);
        text(body, "Use your own private Wi-Fi. Share the invite privately with one receiver. Anyone with it on this network can listen until you stop.", 16);
        status = text(body, "", 16);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        stop = button(body, "Stop direct audio", v -> stopService(new Intent(this, DirectAudioService.class)));
        text(body, "Send to Android or Linux", 20);
        text(body, "Android asks for recording and screen capture permission. Only allowed media and game audio is sent. No microphone or video is streamed. Some apps block capture.", 15);
        send = button(body, "Start sharing audio", v -> {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) consent();
            else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, RECORD);
        });
        copy = button(body, "Copy one-time invite", v -> {
            String secret = DirectAudioService.invitation;
            if (secret.isEmpty()) return;
            ClipData clip = ClipData.newPlainText("Private audio invite", secret);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            getSystemService(ClipboardManager.class).setPrimaryClip(clip);
            Toast.makeText(this, "Invite copied", Toast.LENGTH_SHORT).show();
        });
        text(body, "Receive from Android", 20);
        invitation = new EditText(this);
        invitation.setHint("Paste the sender’s invite");
        invitation.setSingleLine(true);
        invitation.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        invitation.setSaveEnabled(false);
        body.addView(invitation);
        receive = button(body, "Listen", v -> {
            String value = invitation.getText().toString().trim();
            try { new AudioInvite(value); }
            catch (IOException e) { invitation.setError(e.getMessage()); return; }
            startForegroundService(new Intent(this, DirectAudioService.class)
                    .setAction("receive").putExtra("invite", value));
            invitation.setText("");
        });
        setContentView(scroll);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 23);
    }

    private void consent() {
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        Intent grant = Build.VERSION.SDK_INT >= 34
                ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : manager.createScreenCaptureIntent();
        startActivityForResult(grant, CAPTURE);
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code == RECORD && results.length > 0) {
            if (results[0] == PackageManager.PERMISSION_GRANTED) consent();
            else Toast.makeText(this, "Allow audio recording to share media.", Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == CAPTURE && result == RESULT_OK && data != null)
            startForegroundService(new Intent(this, DirectAudioService.class)
                    .setAction("send").putExtra("grant", data));
    }

    private final Runnable refresh = new Runnable() {
        public void run() {
            boolean active = DirectAudioService.active;
            String value = DirectAudioService.status;
            if (!value.contentEquals(status.getText())) status.setText(value);
            stop.setVisibility(active ? View.VISIBLE : View.GONE);
            copy.setVisibility(DirectAudioService.invitation.isEmpty() ? View.GONE : View.VISIBLE);
            send.setEnabled(!active);
            receive.setEnabled(!active);
            invitation.setEnabled(!active);
            ui.postDelayed(this, 400);
        }
    };
    @Override protected void onResume() { super.onResume(); refresh.run(); }
    @Override protected void onPause() { ui.removeCallbacks(refresh); super.onPause(); }
}
