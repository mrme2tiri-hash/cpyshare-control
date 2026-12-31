package local.tablet.companion;

import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.IOException;

/** Android's consent-based, view-only counterpart to Direct video. */
public final class ScreenActivity extends Activity {
    private static final int CAPTURE = 1, SCAN = 2, CAMERA = 3;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout body, idle;
    private TextView status;
    private EditText code;
    private Button copy, stop;
    private ImageView qr;
    private QrZoom zoom;
    private Palette palette;
    private String shown = "";

    static AudioInvite parse(String value) throws IOException {
        if (value == null || !value.trim().startsWith("cpyv/")) throw new IOException("Invalid screen invite");
        return new AudioInvite("cpy1/" + value.trim().substring(5));
    }

    private int dp(int n) { return Math.round(n * getResources().getDisplayMetrics().density); }

    private Button action(String title, View.OnClickListener click) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(title);
        b.setTextColor(palette.ink);
        b.setBackground(VideoPicker.round(palette.fill, dp(26)));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        b.setMinHeight(dp(50));
        body.addView(b, lp);
        if (DirectAudioActivity.isTV(this)) AppDialog.navigation(b, Palette.dark(this));
        return b;
    }

    private TextView text(String value, int size) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextColor(palette.ink);
        t.setTextSize(size);
        t.setPadding(0, dp(16), 0, dp(6));
        body.addView(t);
        return t;
    }

    @Override public void onCreate(Bundle state) {
        boolean dark = Palette.dark(this);
        setTheme(dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
        palette = new Palette(this, dark);
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.setBackgroundColor(palette.page);
        body = new LinearLayout(this);
        body.setPadding(dp(18), dp(12), dp(18), dp(24));
        body.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(body);
        text("Screen sharing", 24);
        status = text("", 16);
        qr = new ImageView(this);
        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        body.addView(qr, -1, dp(272));
        zoom = new QrZoom(this, qr);
        copy = action("Copy invite", v -> {
            if (shown.isEmpty()) return;
            ClipData clip = ClipData.newPlainText("Screen invite", shown);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        });
        stop = action("Stop sharing", v -> stopService(new Intent(this, ScreenService.class)));
        LinearLayout root = body;
        body = idle = new LinearLayout(this);
        idle.setOrientation(LinearLayout.VERTICAL);
        root.addView(idle);
        Button share = action("Share my screen", v -> {
            try {
                startActivityForResult(getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), CAPTURE);
            } catch (RuntimeException unavailable) { toast("Screen capture is unavailable on this device."); }
        });
        share.setTextColor(palette.onAccent);
        share.setBackground(VideoPicker.round(palette.accent, dp(26)));
        text("View another screen", 19);
        if (getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
            action("Scan screen QR", v -> {
                if (checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scan();
                else requestPermissions(new String[]{android.Manifest.permission.CAMERA}, CAMERA);
            });
        code = new EditText(this);
        code.setHint("Paste a screen invite");
        code.setSingleLine();
        code.setSaveEnabled(false);
        code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        code.setTextColor(palette.ink);
        code.setHintTextColor(palette.muted);
        body.addView(code, -1, dp(56));
        action("View screen", v -> view(code.getText().toString()));
        body = root;
        action("Back", v -> finish());
        setContentView(scroll);
    }

    private void toast(String message) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); }
    private void scan() { startActivityForResult(new Intent(this, ScanActivity.class), SCAN); }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] grants) {
        super.onRequestPermissionsResult(request, names, grants);
        if (request == CAMERA && grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) scan();
    }

    private void view(String invite) {
        if (VideoService.stopViewer != null) { toast("Exit your current preview first."); return; }
        try {
            AudioInvite parsed = parse(invite);
            code.setText("");
            startActivity(new Intent(this, VideoActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("screenInvite", invite.trim()).putExtra("tvAddress", parsed.address.getHostAddress()));
        } catch (IOException invalid) { toast("Use the QR or invite from Screen sharing."); }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null) return;
        if (request == SCAN) view(data.getStringExtra("invite"));
        if (request == CAPTURE) {
            code.setText("");
            try { startForegroundService(new Intent(this, ScreenService.class).putExtra("grant", data)); }
            catch (RuntimeException blocked) { toast("Android blocked screen sharing."); }
        }
    }

    private final Runnable refresh = new Runnable() {
        public void run() {
            ScreenService active = ScreenService.active;
            String value = active == null ? "" : active.invite;
            boolean waiting = !value.isEmpty();
            if (!shown.equals(value)) {
                shown = value;
                zoom.close();
                qr.setImageBitmap(waiting ? ScanActivity.renderCode(value) : null);
            }
            if (active == null || waiting) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
            idle.setVisibility(active == null ? View.VISIBLE : View.GONE);
            stop.setVisibility(active == null ? View.GONE : View.VISIBLE);
            qr.setVisibility(waiting ? View.VISIBLE : View.GONE);
            copy.setVisibility(qr.getVisibility());
            status.setText(active == null ? "Share with one trusted viewer on your private network. View only, without audio or remote control."
                    : waiting ? "Scan on the viewing device within two minutes. Keep this invite private."
                    : active.connected ? "Sharing with one viewer. Open the app you want to show." : "Preparing screen sharing…");
            ui.postDelayed(this, 500);
        }
    };

    @Override protected void onResume() { super.onResume(); refresh.run(); }
    @Override protected void onPause() { ui.removeCallbacks(refresh); super.onPause(); }
    @Override protected void onDestroy() { zoom.close(); super.onDestroy(); }
}
