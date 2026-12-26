package local.tablet.companion;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.view.*;
import android.widget.*;
import io.nayuki.qrcodegen.QrCode;

/** The TV is a sender only. No ADB pairing or remote control is exposed. */
public final class TvActivity extends Activity {
    private static final int RECORD = 31, CAPTURE = 32;
    private static final int BLUE = 0xff9ecbff;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Button toggle;
    private ImageView image;
    private TextView headline, detail, signal;
    private String previous, warning = "";
    private boolean waiting;

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private TextView label(LinearLayout column, String value, int size, int color) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setPadding(0, 0, 0, dp(12));
        column.addView(view);
        return view;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackgroundColor(0xff0e1621);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(42), dp(24), dp(42), dp(24));
        ScrollView scroll = new ScrollView(this);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setPadding(0, 0, dp(26), 0);
        scroll.addView(column);
        row.addView(scroll, new LinearLayout.LayoutParams(0, -2, 1));
        label(column, "cpyshare   /   TV AUDIO", 16, BLUE);
        headline = label(column, "", 28, Color.WHITE);
        detail = label(column, "", 17, 0xffcbd9ea);
        signal = label(column, "", 16, BLUE);
        toggle = new Button(this);
        toggle.setAllCaps(false);
        toggle.setTextSize(18);
        toggle.setFocusable(true);
        toggle.setOnFocusChangeListener((view, focus) -> style(focus));
        style(false);
        toggle.setOnClickListener(v -> {
            if (DirectAudioService.active) {
                stopService(new Intent(this, DirectAudioService.class));
            } else if (!waiting) {
                warning = "";
                waiting = true;
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) consent();
                else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, RECORD);
            }
        });
        column.addView(toggle, -1, dp(58));
        image = new ImageView(this);
        image.setContentDescription("Private audio invitation");
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        int size = Math.min(dp(330), getResources().getDisplayMetrics().widthPixels * 2 / 5);
        row.addView(image, size, size);
        setContentView(row);
        toggle.requestFocus();
    }

    private void style(boolean focus) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(focus ? BLUE : 0xff293a51);
        background.setCornerRadius(dp(12));
        toggle.setTextColor(focus ? 0xff102034 : Color.WHITE);
        toggle.setBackground(background);
    }

    private void consent() {
        try {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            if (manager == null) throw new IllegalStateException();
            Intent intent = Build.VERSION.SDK_INT >= 34
                    ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : manager.createScreenCaptureIntent();
            startActivityForResult(intent, CAPTURE);
        } catch (RuntimeException e) {
            waiting = false;
            warning = "This TV cannot open Android playback capture.";
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        if (code != RECORD) return;
        if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) consent();
        else {
            waiting = false;
            warning = "Audio recording permission is required for media capture.";
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != CAPTURE) return;
        waiting = false;
        if (result != RESULT_OK || data == null) {
            warning = "Capture cancelled or unavailable on this TV.";
            return;
        }
        try {
            startForegroundService(new Intent(this, DirectAudioService.class)
                    .setAction("send").putExtra("grant", data));
        } catch (RuntimeException error) {
            warning = "Fire OS declined to start audio sharing.";
        }
    }

    static Bitmap renderCode(String invite) {
        QrCode qr = QrCode.encodeText(invite, QrCode.Ecc.MEDIUM);
        int scale = 10, size = (qr.size + 8) * scale;
        int[] pixels = new int[size * size];
        for (int y = 0; y < size; y++)
            for (int x = 0; x < size; x++)
                pixels[y * size + x] = qr.getModule(x / scale - 4, y / scale - 4)
                        ? Color.BLACK : Color.WHITE;
        return Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888);
    }

    private final Runnable refresh = new Runnable() {
        public void run() {
            boolean active = DirectAudioService.active;
            String value = DirectAudioService.status;
            String invite = active ? DirectAudioService.invitation : "";
            if (!invite.equals(previous)) {
                previous = invite;
                image.setImageBitmap(invite.isEmpty() ? null : renderCode(invite));
                image.setVisibility(invite.isEmpty() ? View.GONE : View.VISIBLE);
                image.setKeepScreenOn(!invite.isEmpty());
            }
            String hint = warning.isEmpty() ? value : warning;
            if (!active) {
                headline.setText("Listen on your phone");
                detail.setText("Use the same private Wi-Fi. Allow audio recording and screen capture when prompted. Only permitted media audio is sent. No video or microphone is streamed.");
            } else if (!invite.isEmpty()) {
                headline.setText("Scan with your phone");
                detail.setText("Use a QR reader that can copy text. Paste the result in cpyshare control → Direct audio → Receive from Android, then tap Listen. Keep this code private.");
            } else if (value.startsWith("Sending")) {
                headline.setText("Receiver connected");
                detail.setText("Press Home and play a video. Reopen cpyshare TV to check the last signal or stop sharing. Some apps block capture.");
                long last = DirectAudioService.lastSignal;
                long age = (SystemClock.elapsedRealtime() - last) / 1000;
                hint = last == 0 ? "Connected · No audio detected yet" : age < 2
                        ? "Audio detected · 48 kHz stereo" : "Last audio detected " + age + " seconds ago";
            } else {
                headline.setText("Starting audio");
                detail.setText("Keep both devices on the same private network.");
            }
            signal.setText(hint);
            toggle.setText(active ? "Stop sharing" : "Start sharing audio");
            ui.postDelayed(this, 400);
        }
    };

    @Override protected void onResume() { super.onResume(); refresh.run(); }
    @Override protected void onPause() { ui.removeCallbacks(refresh); super.onPause(); }
}
