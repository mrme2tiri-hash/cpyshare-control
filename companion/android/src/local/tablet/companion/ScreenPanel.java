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
final class ScreenPanel {
    private final MainActivity owner;
    private final LinearLayout sender, viewer;
    private final Button viewTab, shareTab;
    private boolean sharing, resumed;
    private static final int CAPTURE = 921, SCAN = 922, CAMERA = 923;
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

    private int dp(int n) { return Math.round(n * owner.getResources().getDisplayMetrics().density); }

    private Button action(String title, View.OnClickListener click) {
        Button b = new Button(owner);
        b.setAllCaps(false);
        b.setText(title);
        Palette.Action role = Palette.action(title, false);
        boolean dark = Palette.dark(owner);
        b.setTextColor(role == null ? palette.ink : role.ink(dark));
        b.setBackground(VideoPicker.round(role == null ? palette.fill : role.surface(dark), dp(26)));
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        b.setMinHeight(dp(50));
        body.addView(b, lp);
        if (DirectAudioActivity.isTV(owner)) AppDialog.navigation(b, Palette.dark(owner));
        return b;
    }

    private TextView text(String value, int size) {
        TextView t = new TextView(owner);
        t.setText(value);
        t.setTextColor(palette.ink);
        t.setTextSize(size);
        t.setPadding(0, dp(16), 0, dp(6));
        body.addView(t);
        return t;
    }

    private void heading(String caption, String topic) {
        LinearLayout row = new LinearLayout(owner);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(owner);
        title.setText(caption);
        title.setTextSize(18);
        title.setTextColor(palette.ink);
        row.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Help.question(owner, row, topic, palette.accent);
        body.addView(row);
    }

    ScreenPanel(MainActivity owner, LinearLayout sender, LinearLayout viewer, LinearLayout receive,
                Button viewTab, Button shareTab) {
        this.owner = owner;
        this.sender = sender;
        this.viewer = viewer;
        this.viewTab = viewTab;
        this.shareTab = shareTab;
        viewTab.setOnClickListener(v -> select(false));
        shareTab.setOnClickListener(v -> select(true));
        palette = new Palette(owner, Palette.dark(owner));
        body = sender;
        heading("Screen sharing", "screenshare");
        status = text("", 16);
        qr = new ImageView(owner);
        qr.setScaleType(ImageView.ScaleType.FIT_CENTER);
        body.addView(qr, -1, dp(272));
        zoom = new QrZoom(owner, qr);
        copy = action("Copy invite", v -> {
            if (shown.isEmpty()) return;
            ClipData clip = ClipData.newPlainText("Screen invite", shown);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            owner.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        });
        stop = action("Stop sharing", v -> owner.stopService(new Intent(owner, ScreenService.class)));
        body = idle = new LinearLayout(owner);
        idle.setOrientation(LinearLayout.VERTICAL);
        sender.addView(idle);
        action("Start sharing", v -> {
            try {
                owner.startActivityForResult(owner.getSystemService(MediaProjectionManager.class).createScreenCaptureIntent(), CAPTURE);
            } catch (RuntimeException unavailable) { toast("Screen capture is unavailable on this device."); }
        });
        body = receive;
        heading("View a shared screen", "screenview");
        text("Scan or paste an invite. No ADB needed.", 14);
        if (owner.getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
            action("Scan screen QR", v -> {
                if (owner.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scan();
                else owner.requestPermissions(new String[]{android.Manifest.permission.CAMERA}, CAMERA);
            });
        code = new EditText(owner);
        code.setHint("Paste a screen invite");
        code.setSingleLine();
        code.setSaveEnabled(false);
        code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        code.setTextColor(palette.ink);
        code.setHintTextColor(palette.muted);
        body.addView(code, -1, dp(56));
        action("View screen", v -> view(code.getText().toString()));

    }

    private void toast(String message) { Toast.makeText(owner, message, Toast.LENGTH_LONG).show(); }
    private void scan() { owner.startActivityForResult(new Intent(owner, ScanActivity.class), SCAN); }

    void permission(int request, int[] grants) {
        if (request == CAMERA && grants.length > 0 && grants[0] == PackageManager.PERMISSION_GRANTED) scan();
    }

    private void view(String invite) {
        if (VideoService.stopViewer != null) { toast("Exit your current preview first."); return; }
        try {
            AudioInvite parsed = parse(invite);
            code.setText("");
            owner.startActivity(new Intent(owner, VideoActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("screenInvite", invite.trim()).putExtra("tvAddress", parsed.address.getHostAddress()));
        } catch (IOException invalid) { toast("Use the QR or invite from Screen sharing."); }
    }

    void result(int request, int result, Intent data) {
        if (result != Activity.RESULT_OK || data == null) return;
        if (request == SCAN) view(data.getStringExtra("invite"));
        if (request == CAPTURE) {
            code.setText("");
            try { owner.startForegroundService(new Intent(owner, ScreenService.class).putExtra("grant", data)); }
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
            if (waiting) owner.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            else owner.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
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

    boolean sharing() { return sharing; }

    void select(boolean share) {
        sharing = share;
        viewer.setVisibility(share ? View.GONE : View.VISIBLE);
        sender.setVisibility(share ? View.VISIBLE : View.GONE);
        for (Button tab : new Button[]{viewTab, shareTab}) {
            boolean selected = (tab == shareTab) == share;
            tab.setSelected(selected);
            tab.setBackground(VideoPicker.round(selected ? palette.accent : palette.fill, dp(26)));
            tab.setTextColor(selected ? palette.onAccent : palette.ink);
        }
        ui.removeCallbacks(refresh);
        if (!share) {
            zoom.close();
            owner.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
        } else if (resumed) refresh.run();
    }

    void resume() { resumed = true; if (sharing) refresh.run(); }
    void pause() { resumed = false; ui.removeCallbacks(refresh); }
    void destroy() { pause(); zoom.close(); }
}
