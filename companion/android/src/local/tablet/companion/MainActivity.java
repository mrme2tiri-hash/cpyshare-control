package local.tablet.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.view.WindowInsetsController;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.SeekBar;
import android.widget.ProgressBar;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.Socket;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONObject;

/** Remote for the single cpyshare control profile approved on the PC. */
public final class MainActivity extends Activity {
    private int ink, muted, accent, actionText, cardColor, soft, page, errorColor;
    private Button appearance, picker, power, keypad;
    private LinearLayout pairedAudio, liveDisplay, cameraSettings;
    private Button cameraToggle;
    private TextView inputHint;
    private boolean interactive;
    private ManualKeys keys;
    private android.widget.CheckBox echoOverride;

    private void applyTheme() {
        boolean dark = Palette.dark(this);
        setTheme(dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        Palette colors = new Palette(this, dark);
        ink = colors.ink;
        muted = colors.muted;
        accent = colors.accent;
        actionText = colors.onAccent;
        cardColor = colors.card;
        soft = colors.fill;
        page = colors.page;
        errorColor = dark ? 0xffffb69d : 0xff9f371d;
    }

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout pairing, pairingActions, controls;
    private TextView pairingSteps;
    private EditText code;
    private TextView webcamHint, floorHint, transport, title, summary, message, audioStatus, videoSettings, soundSettings, serverStatus, networkWarning;
    private String launchTransport = "";
    private Button scanPair, retry, pair, paste, recover, editVideo, editAudio, forget, installAudio, installWebcam;
    private final Map<String, Toggle> switches = new LinkedHashMap<>();
    private final Map<String, Button> choices = new LinkedHashMap<>();
    private int port, generation, failures;
    private boolean busy, polling, online;
    private String token, fingerprint;
    private MirrorPreview preview;
    private FullPreview fullscreen;
    private void directVideo() {
        if (VideoService.stopViewer != null) {
            startActivity(new Intent(this, VideoActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        }
        AdbSetup.Start show = new AdbSetup.Start() {
            public boolean video() { return true; }
            public void run(Intent target) {
                if (!resumed) return;
                stopPreview();
                startActivity(target.setClass(MainActivity.this, VideoActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }
        };
        SharingDevices.show(this, getSharedPreferences("direct", MODE_PRIVATE),
                (ip, number, legacy) -> new AdbSetup(this, ip, number, legacy, show));
    }
    private int videoWidth, videoHeight;
    private android.view.TextureView picture;
    private Button previewButton;
    private ScreenPanel screens;
    private String previewId;
    private JSONObject state;
    private AlertDialog dialog;
    private Channel deviceVolume, shareVolume;
    private volatile int mixerRevision;
    private boolean resumed, mixing;

    private final class Channel {
        final String key;
        final SeekBar volume;
        final ProgressBar level;
        final TextView value;
        final AtomicInteger pending = new AtomicInteger(-1);
        boolean dragging;

        Channel(LinearLayout parent, String key, String title) {
            this.key = key;
            LinearLayout row = line(parent);
            TextView name = label(row, title, 15, ink, true);
            name.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            value = label(row, "Inactive", 14, muted, false);
            volume = new SeekBar(MainActivity.this);
            volume.setContentDescription(title + " volume");
            volume.setEnabled(false);
            volume.setThumbTintList(android.content.res.ColorStateList.valueOf(accent));
            volume.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
            volume.setMax(100);
            parent.addView(volume, new LinearLayout.LayoutParams(-1, dp(40)));
            level = new ProgressBar(MainActivity.this, null, android.R.attr.progressBarStyleHorizontal);
            level.setMax(100);
            level.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
            level.setContentDescription(title + " level");
            parent.addView(level, new LinearLayout.LayoutParams(-1, dp(12)));
            volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onStartTrackingTouch(SeekBar bar) { dragging = true; }
                public void onStopTrackingTouch(SeekBar bar) { dragging = false; }
                public void onProgressChanged(SeekBar bar, int n, boolean user) {
                    if (user) {
                        pending.set(n);
                        value.setText(n + "%");
                    }
                }
            });
        }

        void show(JSONObject reading) {
            level.setProgress(reading == null ? 0 : reading.optInt("level"));
            if (reading != null && (dragging || pending.get() >= 0)) return;
            volume.setEnabled(reading != null);
            int n = reading == null ? 0 : reading.optInt("volume");
            volume.setProgress(n);
            value.setText(reading == null ? "Inactive" : n + "%");
        }
    }

    private void stopMixer() {
        mixerRevision++;
        mixing = false;
        for (Channel channel : new Channel[]{deviceVolume, shareVolume}) {
            if (channel == null) continue;
            channel.pending.set(-1);
            channel.show(null);
        }
    }

    // One persistent authenticated connection, separate from controls and PCM.
    private void startMixer() {
        if (otherDevice() || mixing || !resumed || !online || token == null || state == null) return;
        mixing = true;
        final int revision = ++mixerRevision;
        final String pin = fingerprint, key = token;
        final int endpoint = port;
        new Thread(() -> {
            try (Socket socket = Link.socket(pin)) {
                if (!Link.send(socket, endpoint, key + " mixer").optBoolean("mixer")) return;
                socket.setSoTimeout(5000);
                while (revision == mixerRevision) {
                    String command = "mix";
                    for (Channel channel : new Channel[]{deviceVolume, shareVolume}) {
                        int n = channel.pending.getAndSet(-1);
                        if (n >= 0) { command = channel.key + "." + n; break; }
                    }
                    JSONObject sample = Link.exchange(socket, command);
                    ui.post(() -> {
                        if (revision != mixerRevision) return;
                        deviceVolume.show(sample.optJSONObject("device"));
                        shareVolume.show(sample.optJSONObject("share"));
                    });
                    Thread.sleep(sample.has("device") || sample.has("share") ? 160 : 800);
                }
            } catch (Exception unavailable) {
                // A missing meter must never unpair the control session.
            } finally {
                ui.post(() -> { if (revision == mixerRevision) stopMixer(); });
            }
        }, "cpyshare-levels").start();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(radius));
        return bg;
    }

    private LinearLayout box(LinearLayout parent, boolean card) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        if (card) {
            row.setBackground(shape(cardColor, 24));
            row.setPadding(dp(18), dp(12), dp(18), dp(12));
        }
        if (parent != null) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = dp(12);
            parent.addView(row, lp);
        }
        return row;
    }

    private TextView label(LinearLayout parent, String text, int size, int color, boolean bold) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(color);
        v.setTextSize(size);
        if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setPadding(0, dp(5), 0, dp(5));
        parent.addView(v);
        return v;
    }

    private Button button(LinearLayout row, String name, View.OnClickListener action) {
        Button b = new Button(this);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setTranslationZ(0);
        b.setText(name);
        b.setTextSize(14);
        b.setAllCaps(false);
        b.setTextColor(actionText);
        b.setBackground(shape(accent, 24));
        b.setMinWidth(dp(60));
        b.setMinimumWidth(dp(60));
        b.setOnClickListener(action);
        b.setMinHeight(dp(48));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        if (row.getOrientation() == LinearLayout.VERTICAL && row.getChildCount() > 0) lp.topMargin = dp(6);
        row.addView(b, lp);
        return b;
    }

    private final class Toggle {
        final Button off, on;
        final LinearLayout row;

        Toggle(LinearLayout parent, String name, String key) {
            row = box(parent, false);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            TextView title = label(row, name, 16, ink, true);
            title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            if (key.equals("duplicate") || key.equals("floor") || key.equals("fullscreen")
                    || key.equals("webcam") || key.equals("share"))
                Help.question(MainActivity.this, row, key.equals("fullscreen") ? "video"
                        : key.equals("webcam") ? "camera" : key, accent);
            off = button(row, "OFF", v -> choose(key, false));
            on = button(row, "ON", v -> choose(key, true));
            for (Button b : new Button[]{off, on}) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(64), dp(48));
                lp.leftMargin = dp(4);
                b.setLayoutParams(lp);
                b.setContentDescription(name + " " + b.getText());
            }
            switches.put(key, this);
            show(false, false);
        }

        void show(boolean enabled, boolean value) {
            for (Button b : new Button[]{off, on}) {
                boolean selected = (b == on) == value;
                b.setEnabled(enabled && !selected);
                b.setSelected(selected);
                b.setTextColor(selected ? actionText : muted);
                b.setBackground(shape(selected ? (value ? accent : muted) : soft, 12));
                b.setAlpha(enabled ? 1f : .55f);
            }
        }
    }

    @Override public void onCreate(Bundle bundle) {
        applyTheme();
        super.onCreate(bundle);
        // Keep explicit PC pairing launches reachable even when Audio streaming is the launch screen.
        if (!getIntent().hasExtra("port") && !getIntent().getBooleanExtra("pcControls", false)
                && DirectAudioActivity.audioFirst(this)) {
            startActivity(new Intent(this, DirectAudioActivity.class));
            finish();
            return;
        }
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(page);
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout body = box(null, false);
        body.setPadding(dp(16), dp(DirectAudioActivity.isTV(this) ? 28 : 12), dp(16), dp(28));
        scroll.addView(body, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL));
        scroll.addOnLayoutChangeListener((v, a, b, c, d, e, f, g, h) -> {
            int width = Math.min(dp(560), c - a - v.getPaddingLeft() - v.getPaddingRight());
            if (width > 0 && body.getLayoutParams().width != width) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) body.getLayoutParams();
                lp.width = width;
                body.setLayoutParams(lp);
            }
        });
        LinearLayout head = line(body);
        head.setGravity(Gravity.CENTER_VERTICAL);
        label(head, "Mirroring controls", 20, ink, false)
                .setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        Button audio = button(head, "Audio streaming", v ->
                startActivity(new Intent(this, DirectAudioActivity.class)));
        audio.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1.15f));
        audio.setTextColor(ink);
        audio.setBackground(shape(soft, 24));

        LinearLayout tabs = line(body);
        Button viewTab = half(tabs, "View", null);
        Button shareTab = half(tabs, "Share", null);
        LinearLayout sender = box(body, true);
        LinearLayout viewer = box(body, false);
        LinearLayout receive = box(viewer, true);
        screens = new ScreenPanel(this, sender, viewer, receive, viewTab, shareTab);
        screens.select(bundle != null ? bundle.getBoolean("shareScreen") : getIntent().getBooleanExtra("shareScreen", false));
        LinearLayout advanced = line(viewer);
        advanced.setGravity(Gravity.CENTER_VERTICAL);
        Button direct = half(advanced, "Advanced direct video", v -> directVideo());
        Help.question(this, advanced, "advanced", accent);
        direct.setTextColor(ink);
        direct.setBackground(shape(soft, 24));

        LinearLayout header = line(viewer);
        header.setGravity(Gravity.CENTER_VERTICAL);
        transport = label(header, "PC dashboard", 17, accent, true);
        transport.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        Help.question(this, header, "pcdashboard", accent);
        picker = button(viewer, "", v -> pickDevice());
        picker.setVisibility(View.GONE);
        title = label(viewer, "", 20, ink, true);
        title.setVisibility(View.GONE);
        summary = label(viewer, "", 16, muted, false);
        networkWarning = label(viewer, "", 14, errorColor, true);
        networkWarning.setVisibility(View.GONE);
        message = label(viewer, "", 15, errorColor, false);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        message.setVisibility(View.GONE);
        message.addTextChangedListener(new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                message.setVisibility(s.length() == 0 ? View.GONE : View.VISIBLE);
            }
            public void afterTextChanged(android.text.Editable s) {}
        });

        retry = button(viewer, "Retry controls", v -> {
            if (!busy && !polling) command("status");
        });
        forget = button(viewer, "Forget this session", v -> {
            dialog = new AppDialog(this).setTitle("Forget this session?")
                    .setMessage("This stops audio playback on this device. On the PC, disconnect the old session and choose Pair device over USB or Wi-Fi.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Forget", (d, which) -> endSession()).show();
        });
        pairing = box(viewer, true);
        label(pairing, "Pairing required", 20, ink, true);
        pairingSteps = label(pairing, "", 15, muted, false);
        code = new EditText(this);
        code.setHint("Pairing code");
        code.setTextColor(ink);
        code.setHintTextColor(muted);
        code.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        code.setSingleLine(true);
        code.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        code.setFilters(new InputFilter[]{new InputFilter.LengthFilter(8)});
        code.setSaveEnabled(false);
        code.setOnEditorActionListener((v, action, event) -> {
            boolean enter = event != null && (event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    || event.getKeyCode() == KeyEvent.KEYCODE_NUMPAD_ENTER);
            if (!enter && action != EditorInfo.IME_ACTION_DONE) return false;
            if (event == null || event.getAction() == KeyEvent.ACTION_DOWN) submitCode();
            return true;
        });
        pairing.addView(code);
        scanPair = button(pairing, "Scan pairing QR", v -> {
            String permission = android.Manifest.permission.CAMERA;
            if (checkSelfPermission(permission) == android.content.pm.PackageManager.PERMISSION_GRANTED)
                scanPairing();
            else requestPermissions(new String[]{permission}, PAIR_CAMERA);
        });
        pairingActions = line(pairing);
        paste = half(pairingActions, "Paste code", v -> pasteCode());
        pair = half(pairingActions, "Pair", v -> submitCode());


        controls = box(viewer, false);
        LinearLayout session = box(controls, true);
        label(session, "Session controls", 19, ink, true);
        picture = new android.view.TextureView(this);
        picture.setOpaque(false);
        picture.setOnClickListener(v -> {
            if (preview == null || fullscreen != null || videoWidth <= 0) return;
            fullscreen = new FullPreview(this, preview, port, fingerprint, token, previewId,
                    () -> fullscreen = null, this::stopPreview);
            fullscreen.resize(videoWidth, videoHeight);
            fullscreen.show();
        });
        android.view.GestureDetector taps = new android.view.GestureDetector(this,
                new android.view.GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDown(android.view.MotionEvent e) { return true; }
                    @Override public boolean onDoubleTap(android.view.MotionEvent e) {
                        return picture.performClick();
                    }
                });
        taps.setIsLongpressEnabled(false);
        picture.setOnTouchListener((v, event) -> {
            taps.onTouchEvent(event);
            return true;
        });
        picture.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            if (videoWidth > 0) FullPreview.fit(picture, videoWidth, videoHeight);
        });
        picture.setVisibility(View.GONE);
        session.addView(picture, -1, dp(204));
        previewButton = button(session, "Show preview", v -> togglePreview());
        previewCaption("Show preview");
        new Toggle(session, "Session", "mirror");
        recover = button(session, "Restart scrcpy for this device", v -> command("recover"));

        LinearLayout capture = box(controls, true);
        label(capture, "Video", 19, ink, true);
        optionRow(capture, "preset", "Latency", "Quality");
        new Toggle(capture, "Video and input", "video");
        videoSettings = label(capture, "", 14, muted, false);
        editVideo = button(capture, "Edit video settings", v -> editStream(false));
        new Toggle(capture, "Cursor", "cursor");
        new Toggle(capture, "Device screen", "screen");
        new Toggle(capture, "Fullscreen", "fullscreen");
        new Toggle(capture, "Borderless", "borderless");

        liveDisplay = box(capture, false);
        new Toggle(liveDisplay, "Stay awake while plugged in", "stay");
        power = button(liveDisplay, "Send Power button", v -> command("power"));
        inputHint = label(liveDisplay, "", 14, muted, false);
        keypad = button(liveDisplay, "PIN or password", v -> {
            if (!online || state == null || !state.optBoolean("keypad") || !otherDevice()) return;
            closeKeys();
            stopPreview();
            keys = new ManualKeys(this, state.optString("name"), state.optString("profile"), port, fingerprint, token);
        });
        LinearLayout sound = box(controls, true);
        label(sound, "Audio", 19, ink, true);
        label(sound, "Device → PC", 16, ink, true);
        new Toggle(sound, "Play device audio on PC", "playback");
        new Toggle(sound, "Duplicate audio", "duplicate");
        new Toggle(sound, "Keep volume above 0", "floor");
        floorHint = label(sound, "", 14, muted, false);
        pairedAudio = box(sound, false);
        deviceVolume = new Channel(pairedAudio, "device", "Device → PC");
        LinearLayout integration = line(pairedAudio);
        integration.setGravity(Gravity.CENTER_VERTICAL);
        label(integration, "Audio Share integration", 19, ink, true)
                .setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        Help.question(this, integration, "echo", accent);
        serverStatus = label(pairedAudio, "", 14, muted, false);
        installAudio = button(pairedAudio, "Install Audio Share on PC", v -> command("share.install"));
        echoOverride = new android.widget.CheckBox(this);
        echoOverride.setText("Disable echo protection once · I know what I’m doing");
        echoOverride.setTextColor(ink);
        echoOverride.setMinHeight(dp(48));
        pairedAudio.addView(echoOverride);
        new Toggle(pairedAudio, "Share on PC", "share");
        new Toggle(pairedAudio, "PC → Device", "audio");
        audioStatus = label(pairedAudio, "", 14, muted, false);
        shareVolume = new Channel(pairedAudio, "share", "Playback volume");

        button(sound, "Device A → PC → Device B  ›", v ->
                startActivity(new Intent(this, DirectAudioActivity.class).putExtra("showListen",true)));
        soundSettings = label(sound, "", 14, muted, false);
        editAudio = button(sound, "Edit audio settings", v -> editStream(true));

        LinearLayout peripherals = box(controls, true);
        label(peripherals, "Mic & camera", 19, ink, true);
        new Toggle(peripherals, "Microphone", "mic");
        new Toggle(peripherals, "Webcam", "webcam");
        webcamHint = label(peripherals, "Set up Webcam on the PC and turn it on there once for this device. Use USB or secure Wireless debugging.", 14, muted, false);
        installWebcam = button(peripherals, "Install Webcam on PC", v -> command("webcam.install"));
        new Toggle(peripherals, "PC preview · 20 s", "preview");
        LinearLayout camera = box(peripherals, false);
        fold(peripherals, "Camera settings", camera);
        optionRow(camera, "camera", "Front", "Back");
        optionRow(camera, "rotate", "0°", "90°", "180°", "270°");
        new Toggle(camera, "Mirror left/right", "reflect");
        new Toggle(camera, "Flip top/bottom", "flip");


        appearance = button(body, Palette.label(this), v -> dialog = Palette.choose(this, () -> busy));
        appearance.setTextColor(ink);
        appearance.setBackground(shape(soft, 24));
        button(body, "Backup and restore", v -> SettingsBackup.show(this));
        button(body, "FAQ & Help", v -> Help.faq(this));
        setContentView(scroll);
        if (DirectAudioActivity.isTV(this)) {
            AppDialog.navigation(scroll, actionText != 0xffffffff);
        }
        // Android 11+ needs the window's decor view before looking up the insets controller.
        Palette.styleBars(this, page, actionText == 0xffffffff);
        // An older activity recreated after pairing must not replay its old launch.
        begin(bundle != null && SessionStore.hasCachedSession() ? new Intent() : getIntent());
    }

    private LinearLayout line(LinearLayout parent) {
        LinearLayout row = box(parent, false);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private Button half(LinearLayout row, String name, View.OnClickListener action) {
        Button b = button(row, name, action);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), 1);
        if (row.getChildCount() > 1) lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        return b;
    }

    private void fold(LinearLayout parent, String name, LinearLayout content) {
        cameraSettings = content;
        Button toggle = cameraToggle = button(box(parent, false), name, v -> {
            boolean open = content.getVisibility() == View.VISIBLE;
            content.setVisibility(open ? View.GONE : View.VISIBLE);
            ((Button)v).setText(open ? name : "Hide camera settings");
        });
        toggle.setTextColor(accent);
        toggle.setBackground(shape(soft, 24));
        parent.removeView(content);
        parent.addView(content);
    }

    private void optionRow(LinearLayout parent, String key, String... options) {
        LinearLayout row = line(parent);
        for (String name : options) {
            String cmd = key + "." + name.toLowerCase(java.util.Locale.ROOT).replace("°", "");
            choices.put(cmd, half(row, name, v -> command(cmd)));
        }
    }

    private void editStream(boolean audio) {
        JSONArray values = state.optJSONArray("stream");
        if (values == null || values.length() != 5) return;
        ScrollView scroll = new ScrollView(this);
        LinearLayout form = box(null, true);
        scroll.addView(form);
        String[] names = {"Max size (px)", "Max FPS", "Video bitrate (4M)", "Audio bitrate (128K)", "Audio buffer (ms)"};
        EditText[] fields = new EditText[names.length];
        for (int i = audio ? 3 : 0; i < (audio ? 5 : 3); i++) {
            label(form, names[i], 14, muted, true);
            EditText field = fields[i] = new EditText(this);
            field.setSingleLine(true);
            field.setTextColor(ink);
            field.setInputType(i == 2 || i == 3 ? InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                    : InputType.TYPE_CLASS_NUMBER);
            field.setText(values.optString(i));
            form.addView(field);
        }
        dialog = new AppDialog(this).setTitle(audio ? "Audio settings" : "Video settings").setView(scroll)
                .setNegativeButton("Cancel", null).setPositiveButton("Review", null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String[] parts = new String[fields.length];
            String[] patterns = {"[0-9]{1,5}", "[0-9]{1,3}", "[0-9]{1,8}[KkMm]?", "[0-9]{1,8}[KkMm]?", "[0-9]{1,4}"};
            for (int i = audio ? 3 : 0; i < (audio ? 5 : 3); i++) {
                parts[i] = fields[i].getText().toString().trim();
                if (!parts[i].matches(patterns[i])) {
                    fields[i].setError("Check this value");
                    return;
                }
            }
            dialog.dismiss();
            command(audio ? "sound." + parts[3] + "," + parts[4]
                    : "picture." + parts[0] + "," + parts[1] + "," + parts[2]);
        });
    }

    private void pasteCode() {
        ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
        CharSequence raw = clip == null || clip.getItemCount() == 0 ? null : clip.getItemAt(0).getText();
        String digits = raw == null ? "" : raw.toString().trim();
        if (!digits.matches("[0-9]{8}")) {
            message.setText("Copy the eight digits on the PC. In scrcpy, you can also paste into the field with Ctrl+V.");
            return;
        }
        code.setText(digits);
        code.setSelection(8);
        message.setText("");
        hideKeyboard();
    }

    private void hideKeyboard() {
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(code.getWindowToken(), 0);
        code.clearFocus();
        if (DirectAudioActivity.isTV(this) && pair.isShown()) pair.requestFocus();
    }

    private static final int PAIR_CAMERA = 910, PAIR_SCAN = 911;

    private void scanPairing() {
        if (busy || port == 0 || token != null) return;
        startActivityForResult(new Intent(this, ScanActivity.class)
                .putExtra("pairFingerprint", fingerprint), PAIR_SCAN);
    }

    @Override public void onRequestPermissionsResult(int request, String[] names, int[] results) {
        super.onRequestPermissionsResult(request, names, results);
        if (screens != null) screens.permission(request, results);
        if (request != PAIR_CAMERA) return;
        if (results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED)
            scanPairing();
        else message.setText("Camera unavailable. Enter the eight digits instead.");
    }

    private void submitCode() {
        if (busy || port == 0 || token != null) return;
        String digits = code.getText().toString();
        if (!digits.matches("[0-9]{8}")) {
            message.setText("Enter all eight digits.");
            return;
        }
        hideKeyboard();
        request("pair " + digits, null);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (screens != null) screens.select(intent.getBooleanExtra("shareScreen", false));
        if (intent.hasExtra("port")) {
            setIntent(intent);
            begin(intent);
        } else if (intent.getBooleanExtra("pcControls", false)) {
            refreshControls();
        }
    }

    private void refreshControls() {
        if (busy) return;
        if (!SessionStore.current(token)) {
            // Do not replay old ADB launch extras or clear the newer session.
            begin(new Intent());
        } else if (token != null && !online && !polling) {
            command("status");
        }
    }

    private void begin(Intent intent) {
        closeKeys();
        stopMixer();
        final int revision = ++generation;
        if (dialog != null) dialog.dismiss();
        busy = true;
        polling = online = false;
        failures = 0;
        token = null;
        state = null;
        port = 0;
        launchTransport = "";
        title.setVisibility(View.GONE);
        code.setText("");
        message.setText("");
        summary.setText("Checking the PC link…");
        render();
        int launchPort = intent.getIntExtra("port", 0);
        String pin = intent.getStringExtra("fingerprint");
        boolean launch = launchPort >= 35000 && launchPort < 55000 && pin != null && pin.matches("[0-9a-f]{64}");
        worker.execute(() -> {
            boolean updated = SessionStore.previousBuild(getApplicationContext());
            String[] saved = SessionStore.load(getApplicationContext());
            boolean restore = saved != null && (!launch || (launchPort == Integer.parseInt(saved[0]) && pin.equals(saved[1])));
            if (launch && !restore) SessionStore.clear(getApplicationContext());
            ui.post(() -> {
                if (revision != generation) return;
                busy = false;
                if (restore) {
                    port = Integer.parseInt(saved[0]);
                    fingerprint = saved[1];
                    token = saved[2];
                    summary.setText("Reconnecting to your PC…");
                    command("status");
                } else {
                    if (launch) {
                        stopService(new Intent(this, SpeakerService.class));
                        port = launchPort;
                        fingerprint = pin;
                        String route = intent.getStringExtra("transport");
                        launchTransport = "legacy".equals(route) ? "Legacy 5555"
                                : "unverified".equals(route) ? "Unverified Wi-Fi"
                                : "wifi".equals(route) ? "Wi-Fi" : "USB";
                    }
                    summary.setText(launch ? launchTransport + " link ready to pair"
                            : updated ? "Companion updated. Pair again to restore controls."
                            : "Pair to manage mirroring sessions on Linux.");
                }
                render();
            });
        });
    }

    private void choose(String key, boolean value) {
        if (key.equals("share") && value && echoOverride.isChecked()) {
            echoOverride.setChecked(false);
            command("share.override");
        } else if (!key.equals("audio")) {
            command(key + (value ? ".on" : ".off"));
        } else if (value) {
            if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS")
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
            }
            startForegroundService(new Intent(this, SpeakerService.class)
                    .putExtra("port", port).putExtra("token", token).putExtra("fingerprint", fingerprint));
        } else {
            stopService(new Intent(this, SpeakerService.class));
        }
    }

    private boolean otherDevice() { return state != null && state.optBoolean("other"); }

    private void previewCaption(String caption) {
        previewButton.setText(caption);
        Palette.Action role = Palette.action(caption, false);
        previewButton.setBackground(shape(role.surface(Palette.dark(this)), 24));
        previewButton.setTextColor(role.ink(Palette.dark(this)));
    }

    private void stopPreview() {
        if (preview == null) return;
        AppLog.event(this, "Preview closed");
        MirrorPreview old = preview;
        preview = null;
        if (fullscreen != null) fullscreen.dismiss();
        videoWidth = videoHeight = 0;
        old.close();
        picture.setSurfaceTextureListener(null);
        picture.setVisibility(View.GONE);
        previewCaption("Show preview");
    }

    private void togglePreview() {
        if (preview != null) { stopPreview(); return; }
        if (!resumed || !interactive || busy || !MirrorPreview.eligible(state)) return;
        AppLog.event(this, "Preview requested");
        MirrorPreview current = preview = new MirrorPreview();
        previewId = state.optString("profile");
        picture.setContentDescription("Live preview of " + state.optString("name") + ". Double tap for fullscreen.");
        previewCaption("Cancel preview");
        picture.setVisibility(View.VISIBLE);
        current.start(port, fingerprint, token, previewId, picture, new MirrorPreview.Listener() {
            public void size(int width, int height) {
                ui.post(() -> {
                    if (preview != current || !resumed) return;
                    videoWidth = width;
                    videoHeight = height;
                    FullPreview.fit(picture, width, height);
                    if (fullscreen != null) fullscreen.resize(width, height);
                    previewCaption("Hide preview");
                });
            }
            public void ended(String reason) {
                ui.post(() -> {
                    if (preview == current) AppLog.event(MainActivity.this, "Preview stream ended");
                    if (preview == current) { stopPreview(); message.setText(reason); }
                });
            }
        });
    }

    private void closeKeys() {
        if (keys != null) keys.close();
        keys = null;
    }

    private void pickDevice() {
        JSONArray devices = state == null ? null : state.optJSONArray("devices");
        if (devices == null || busy || !online) return;
        String[] names = new String[devices.length()];
        int selected = -1;
        for (int i = 0; i < names.length; i++) {
            JSONObject device = devices.optJSONObject(i);
            if (device == null) return;
            names[i] = device.optString("name") + (device.optBoolean("paired") ? " · This device" : "");
            if (device.optString("id").equals(state.optString("profile"))) selected = i;
        }
        dialog = new AppDialog(this).setTitle("PC dashboard").setSingleChoiceItems(names, selected, (d, i) -> {
            d.dismiss();
            JSONObject next = devices.optJSONObject(i);
            if (token == null || !online || busy || next == null) return;
            String id = next.optString("id");
            if (!id.matches("[A-Za-z0-9_-]{1,64}")) return;
            closeKeys();
            stopPreview();
            request(token + " " + (next.optBoolean("paired") ? "status" : "target." + id + ".status"), "switch");
        }).setNegativeButton("Cancel", null).show();
    }

    private void command(String cmd) {
        String prefix = otherDevice() ? "target." + state.optString("profile") + "." : "";
        if (token != null && (online || cmd.equals("status"))) request(token + " " + prefix + cmd, cmd);
    }

    private void endSession() {
        closeKeys();
        stopMixer();
        launchTransport = "";
        generation++;
        token = null;
        port = 0;
        state = null;
        online = polling = busy = false;
        SessionStore.clear(getApplicationContext());
        stopService(new Intent(this, SpeakerService.class));
        title.setVisibility(View.GONE);
        summary.setText("The PC control session ended.");
        message.setText("");
        render();
    }

    // An authenticated systemd invocation identifies one PC sharing session.
    // Consuming it once lets the listener opt out without stopping the server.
    private void followShare() {
        if (!resumed || !online || state == null || !state.has("share")) return;
        if (!state.optBoolean("share")) {
            if (SpeakerService.active) stopService(new Intent(this, SpeakerService.class));
            return;
        }
        String id = state.optString("shareSession");
        android.content.SharedPreferences prefs = getSharedPreferences("appearance", MODE_PRIVATE);
        if (id.isEmpty() || id.equals(prefs.getString("playedShare", ""))) return;
        prefs.edit().putString("playedShare", id).apply();
        if (!SpeakerService.active) choose("audio", true);
    }

    private void enableControls(View view, boolean enabled) {
        view.setEnabled(enabled);
        if (view instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup)view;
            for (int i = 0; i < group.getChildCount(); i++)
                enableControls(group.getChildAt(i), enabled);
        }
    }

    private void connectionState(boolean connected) {
        if (interactive && connected) return;
        interactive = connected;
        enableControls(controls, connected);
        controls.setAlpha(connected ? 1f : .52f);
        cameraSettings.setVisibility(connected ? View.GONE : View.VISIBLE);
        cameraToggle.setText("Camera settings");
        if (connected) {
            // Only a live mixer reading may enable a volume slider.
            deviceVolume.volume.setEnabled(false);
            shareVolume.volume.setEnabled(false);
        } else {
            closeKeys();
            inputHint.setVisibility(View.VISIBLE);
            if (mixing) stopMixer();
            pairedAudio.setVisibility(View.VISIBLE);
            liveDisplay.setVisibility(View.VISIBLE);
            inputHint.setText("Pair and connect to your PC to use these controls.");
            if (state == null) {
                installAudio.setVisibility(View.VISIBLE);
                installAudio.setText("Install Audio Share on PC");
                installWebcam.setVisibility(View.VISIBLE);
                echoOverride.setVisibility(View.VISIBLE);
                echoOverride.setChecked(false);
                for (Toggle toggle : switches.values()) toggle.show(false, false);
                for (Button choice : choices.values()) choice.setSelected(false);
                videoSettings.setText("");
                soundSettings.setText("");
                serverStatus.setText("");
                floorHint.setText("");
                webcamHint.setText("");
            }
        }
    }

    private void renderAudio() {
        boolean ready = !busy && online && state != null && state.optBoolean("share");
        switches.get("audio").show(interactive && (ready || SpeakerService.active), SpeakerService.active);
        audioStatus.setText(SpeakerService.paused ? "PC audio paused. Tap Play in Android’s media controls to listen live." : SpeakerService.status);
    }

    private void render() {
        boolean paired = token != null;
        boolean offline = paired && !online && failures > 0;
        retry.setVisibility(offline ? View.VISIBLE : View.GONE);
        retry.setEnabled(!busy && !polling);
        forget.setVisibility(offline ? View.VISIBLE : View.GONE);
        pairing.setVisibility(paired || (busy && port == 0) ? View.GONE : View.VISIBLE);
        if (!paired) {
            pairingSteps.setText(port == 0
                    ? "On the PC, select this device and open Device settings → Companion → Pair device. "
                            + "The eight-digit code field will appear here."
                    : "Scan the QR on your PC or enter the eight digits and tap Pair.");
            scanPair.setVisibility(port == 0 ? View.GONE : View.VISIBLE);
            scanPair.setEnabled(!busy && port != 0);
            pairingActions.setVisibility(port == 0 ? View.GONE : View.VISIBLE);
            code.setVisibility(port == 0 ? View.GONE : View.VISIBLE);
        }
        connectionState(paired && online && state != null);
        boolean available = interactive && MirrorPreview.eligible(state);
        if (!available || !state.optString("profile").equals(previewId)) stopPreview();
        previewButton.setVisibility(!interactive || available ? View.VISIBLE : View.GONE);
        previewButton.setEnabled(available && !busy);
        pair.setEnabled(!busy && port != 0);
        paste.setEnabled(!busy && port != 0);
        code.setEnabled(!busy && port != 0);
        pair.setText(busy && port != 0 ? "Pairing…" : "Pair");
        boolean dashboard = paired && state != null && state.optJSONArray("devices") != null;
        String route = paired && state != null ? state.optString("transport") : launchTransport;
        String device = state == null ? "" : state.optString("name");
        picker.setText(!paired ? (busy ? "Checking…" : "Not paired")
                : offline ? "Controls offline" : !online ? "Reconnecting…"
                : (device.isEmpty() ? "Paired" : device) + (dashboard ? "   ▾" : ""));
        picker.setEnabled(dashboard && online && !busy);
        picker.setAlpha(picker.isEnabled() ? 1f : .75f);
        picker.setVisibility(View.VISIBLE);
        appearance.setEnabled(!busy);
        transport.setText(paired && online && route != null && !route.isEmpty()
                ? "PC dashboard  ·  " + route : "PC dashboard");
        boolean legacy = "Legacy 5555".equals(route);
        boolean warn = legacy || "Unverified Wi-Fi".equals(route);
        networkWarning.setVisibility(warn ? View.VISIBLE : View.GONE);
        if (warn) {
            networkWarning.setText((legacy ? "Legacy ADB on port 5555 is unencrypted. "
                    : "ADB encryption could not be verified. ")
                    + "Use only a secure network you control. Avoid public, shared or someone else’s Wi-Fi.");
        }
        if (state != null) {

            boolean live = interactive && state.optBoolean("liveVideo");
            pairedAudio.setVisibility(interactive && otherDevice() ? View.GONE : View.VISIBLE);
            power.setEnabled(live && !busy);
            power.setAlpha(live || !interactive ? 1f : .55f);
            boolean usable = live && state.optBoolean("keypad");
            keypad.setEnabled(usable && !busy);
            keypad.setAlpha(usable || !interactive ? 1f : .55f);
            if (interactive) inputHint.setText(!live ? "Start video mirroring on the PC to use live controls."
                    : !otherDevice() ? "Select a different PC device for PIN or password entry."
                    : !usable ? "Allow manual keys on the PC and use USB or encrypted Wireless debugging." : "");
            inputHint.setVisibility(usable ? View.GONE : View.VISIBLE);
            if (!usable) closeKeys();
            title.setText(state.optString("name"));
            title.setVisibility(View.GONE);
            if (online) {
                long expiry = state.optLong("leaseExpires") * 1000L;
                summary.setText(state.optString("status") + (expiry == 0 ? "" : expiry == 253402300799000L ? "\nPaired until revoked" : "\nPaired until "
                        + java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT,
                            java.text.DateFormat.SHORT).format(new java.util.Date(expiry))));
            }
            boolean enabled = interactive && !busy;
            boolean cameraReady = state.optBoolean("webcamReady") || state.optBoolean("webcam");
            boolean installedCamera = cameraReady || state.optBoolean("webcamInstalled");
            webcamHint.setVisibility(cameraReady ? View.GONE : View.VISIBLE);
            webcamHint.setText(installedCamera
                    ? "Turn Webcam on once on the PC to authorize this device."
                    : "Review installation and approve root access on the PC only. Use at your own risk. Prefer USB or secure Wireless debugging.");
            installWebcam.setVisibility(installedCamera ? View.GONE : View.VISIBLE);
            installWebcam.setEnabled(enabled && !installedCamera);
            boolean hasFloor = state.has("floor");
            boolean floorLocked = state.optBoolean("floorOverride");
            floorHint.setVisibility(hasFloor && !floorLocked ? View.GONE : View.VISIBLE);
            floorHint.setText(!hasFloor ? "Update cpyshare control on the PC to use this option."
                    : floorLocked ? "The PC’s shared AUDIO_FLOOR setting controls all devices."
                    : "If the PC goes silent at zero, turn this on for this device. During duplication, one Volume Up press at zero may make the speaker audible.");
            for (Map.Entry<String, Toggle> item : switches.entrySet()) {
                String key = item.getKey();
                if (key.equals("audio")) continue;
                boolean allowed = enabled;
                if (key.equals("stay")) allowed &= live && state.has("stay");
                if (key.equals("floor")) allowed &= hasFloor && !floorLocked;
                if (key.equals("borderless")) allowed &= !state.optBoolean("fullscreen");
                if (key.equals("webcam")) allowed &= cameraReady;
                if (key.equals("preview")) allowed &= state.optBoolean("webcam");
                if (key.equals("share")) allowed &= state.optBoolean("server") || state.optBoolean("share");
                item.getValue().show(allowed, state.optBoolean(key));
            }
            for (Map.Entry<String, Button> item : choices.entrySet()) {
                String key = item.getKey().split("[.]")[0];
                String value = state.optString(key.equals("rotate") ? "rotation" : key);
                boolean selected = item.getKey().equals(key + "." + value);
                Button b = item.getValue();
                b.setEnabled(enabled && !selected);
                b.setSelected(selected);
                b.setBackground(shape(selected ? accent : soft, 12));
                b.setTextColor(selected ? actionText : muted);
            }
            JSONArray stream = state.optJSONArray("stream");
            if (stream != null) {
                videoSettings.setText(stream.optString(0) + " px · " + stream.optString(1)
                        + " FPS · " + stream.optString(2) + " video");
                soundSettings.setText(stream.optString(3) + " audio · " + stream.optString(4) + " ms buffer");
            }
            boolean installed = state.optBoolean("server");
            boolean installing = state.optBoolean("installing");
            installAudio.setVisibility(installed ? View.GONE : View.VISIBLE);
            installAudio.setEnabled(enabled && !installing);
            installAudio.setText(installing ? "Installing on PC…" : "Install Audio Share on PC");
            String error = state.optString("installError");
            echoOverride.setVisibility(installed && !state.optBoolean("share") ? View.VISIBLE : View.GONE);
            serverStatus.setText(state.optBoolean("echoOverride") ? "Echo protection off for this session."
                    : installed ? "Choose cpyshare Speakers only for the PC apps you want to share."
                    : installing ? "Downloading and verifying Audio Share on the PC."
                    : error.isEmpty() ? "Install the server on the paired Linux PC to enable playback." : error);
            editVideo.setEnabled(enabled);
            editAudio.setEnabled(enabled);
            recover.setEnabled(enabled && state.optBoolean("mirror"));
            recover.setAlpha(recover.isEnabled() ? 1f : .45f);
        }
        renderAudio();
    }

    private void confirm(String cmd, String explanation) {
        if (isFinishing() || isDestroyed()) return;
        dialog = new AppDialog(this).setTitle(otherDevice() ? "Apply to " + state.optString("name") + "?" : "Apply change?").setMessage(explanation)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Apply", (d, which) -> command("confirm." + cmd)).show();
    }

    private void request(String text, String cmd) {
        boolean poll = "status".equals(cmd);
        if (busy || (poll && polling)) return;
        if (poll) {
            polling = true;
            retry.setEnabled(false);
        } else {
            busy = true;
            message.setText("");
            render();
        }
        final int requestPort = port;
        final String pin = fingerprint;
        final int session = generation;
        worker.execute(() -> {
            try (Socket socket = Link.socket(pin)) {
                JSONObject data = Link.send(socket, requestPort, text);
                if (cmd == null && data.has("token"))
                    SessionStore.save(getApplicationContext(), requestPort, pin, data.getString("token"));
                ui.post(() -> {
                    if (session != generation) return;
                    if (!poll || !online) AppLog.event(this, cmd == null ? "Pairing reply" : poll ? "Dashboard online" : "Dashboard command reply");
                    if (poll) polling = false;
                    else busy = false;
                    if (token != null && !SessionStore.current(token)) {
                        begin(new Intent());
                        return;
                    }
                    if (poll && failures > 0) message.setText("");
                    failures = 0;
                    online = true;
                    if (data.optBoolean("resetTarget")) {
                        AppLog.event(this, "Dashboard target reset");
                        if (dialog != null) dialog.dismiss();
                        closeKeys();
                        state = null;
                        title.setVisibility(View.GONE);
                        message.setText("Dashboard access or device changed. Returning to the paired device.");
                        command("status");
                    } else if (data.has("token")) {
                        hideKeyboard();
                        token = data.optString("token");
                        code.setText("");
                        summary.setText("Paired. Loading controls…");
                        command("status");
                    } else if (data.has("confirm")) {
                        confirm(cmd, data.optString("confirm"));
                    } else {
                        state = data;
                        if (!otherDevice()) followShare(); else if (mixing) stopMixer();
                        if (data.optBoolean("webcamRequested")) {
                            Toast.makeText(this, "Check the PC to review webcam setup.", Toast.LENGTH_LONG).show();
                        }
                    }
                    render();
                });
            } catch (Exception error) {
                ui.post(() -> {
                    if (session != generation) return;
                    if (!poll || failures == 0) AppLog.event(this, (cmd == null ? "Pairing" : "Dashboard") + " failure " + error.getClass().getSimpleName());
                    if (poll) polling = false;
                    else busy = false;
                    if (token != null && !SessionStore.current(token)) {
                        begin(new Intent());
                        return;
                    }
                    if (error instanceof Link.Rejected && ((Link.Rejected)error).expired) {
                        endSession();
                        return;
                    } else if (token != null && (poll || !(error instanceof Link.Rejected))) {
                        online = false;
                        failures++;
                        String cause = error instanceof java.net.SocketTimeoutException
                                ? "The PC took too long to reply."
                                : error instanceof Link.Rejected ? "The PC could not load controls."
                                : error instanceof javax.net.ssl.SSLHandshakeException ? "Could not verify the PC session."
                                : "The control connection is unavailable.";
                        summary.setText(cause + " Mirroring can still work. On the PC, open Device settings → Companion "
                                + "and choose Reconnect. If you see Pair device, pairing is required.");
                        if (!poll) message.setText("Reply lost. Check the setting after reconnection.");
                    } else {
                        String detail = error instanceof Link.Rejected ? error.getMessage()
                                : "Could not reach the PC. Disconnect and choose Pair device again on the PC.";
                        message.setText(detail);
                        if (!poll && token != null) Toast.makeText(this, detail, Toast.LENGTH_LONG).show();
                    }
                    render();
                });
            }
        });
    }

    private final Runnable tick = new Runnable() {
        int count;
        public void run() {
            if (interactive) startMixer(); else if (mixing) stopMixer();
            if (!busy && !polling && token != null && count++ % (failures < 3 ? 4 : 20) == 0) command("status");
            renderAudio();
            ui.postDelayed(this, 500);
        }
    };

    @Override protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        if (screens != null) state.putBoolean("shareScreen", screens.sharing());
    }

    @Override protected void onResume() {
        super.onResume();
        if (isFinishing()) return;
        if (screens != null) screens.resume();
        resumed = true;
        refreshControls();
        if (online && token != null) command("status");
        tick.run();
    }
    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (screens != null) screens.result(request, result, data);
        if (AppLog.result(this, request, result, data)) return;
        if (request == PAIR_SCAN) {
            if (result != RESULT_OK || data == null || token != null || busy) return;
            String digits = ScanActivity.pairCode(data.getStringExtra("invite"), fingerprint);
            if (digits == null) {
                message.setText("Pairing changed. Scan the current QR on your PC.");
                return;
            }
            code.setText(digits);
            submitCode();
            return;
        }
        SettingsBackup.result(this, request, result, data);
    }
    @Override protected void onPause() { if (screens != null) screens.pause(); stopPreview(); closeKeys(); resumed = false; stopMixer(); ui.removeCallbacks(tick); super.onPause(); }
    @Override protected void onDestroy() {
        if (screens != null) screens.destroy();
        generation++;
        if (dialog != null) dialog.dismiss();
        worker.shutdownNow();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
