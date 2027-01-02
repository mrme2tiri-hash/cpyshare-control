package local.tablet.companion;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.*;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.io.IOException;
import java.util.List;

/** Audio streaming, also the default launch screen on TVs. */
public final class DirectAudioActivity extends Activity {
    private static final int CAPTURE = 21, RECORD = 22, CAMERA = 24, SCAN = 25;
    private int accent, ink, muted, cardColor, fill, onAccent;
    private boolean dark;
    private Palette colors;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status, info, scanFeedback;
    private EditText invitation;
    private ImageButton camera;
    private ImageView image;
    private Button send, copy, receive, stop, quality, latency;
    private LinearLayout sender, receiver, connect, share, savedSender, savedReceiver;
    private Button diagnostics, syncNow, savedBridge, forgetBridge, channel, pause, add, captureButton, cinema, stability;
    private final Button[] codec = new Button[2];
    private final Button[] disconnect = new Button[2];
    private LinearLayout tabs, bridgeSection, codecs, peers;
    private LinearLayout mixer, synchronization, healthPanel;
    private TextView networkInfo, captureInfo;
    private final Button[] healthSummary = new Button[2];
    private final TextView[] counters = new TextView[2];
    private final int[] healthIds = new int[2];
    private final SourceRow[] sources = new SourceRow[2];

    private final class SourceRow {
        final LinearLayout body;
        final TextView name;
        final SeekBar volume;
        final LinearLayout levels;
        final SeekBar mediaGain, voiceGain;

        SeekBar gainBar(String title, boolean voice) {
            TextView value = text(levels, title, 14, muted);
            SeekBar bar = new SeekBar(DirectAudioActivity.this);
            bar.setContentDescription(title);
            bar.setMax(100);
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onStartTrackingTouch(SeekBar s) {}
                public void onStopTrackingTouch(SeekBar s) {}
                public void onProgressChanged(SeekBar s, int n, boolean user) {
                    value.setText(title + " · " + n + "%");
                    if (user && mix != null) {
                        if (voice) mix.micLevel = n;
                        else mix.mediaLevel = n;
                    }
                }
            });
            levels.addView(bar, -1, dp(48));
            return bar;
        }
        final Button mute, speakers, micAction;
        final ImageButton details, playback;
        boolean showingPlay = true;
        final LinearLayout media;
        final TextView track;
        final ProgressBar progress;
        final ImageView artwork;
        NowPlaying last;
        final int slot;

        void sendKey(int key) {
            if (mix != null && DirectAudioService.active)
                startService(new Intent(DirectAudioActivity.this, DirectAudioService.class)
                        .setAction("media").putExtra("slot", slot).putExtra("source", mix.id).putExtra("key", key));
        }

        void bindKey(ImageButton button, String title, String resource, int fallback, int key) {
            button.setContentDescription(title + " · Source " + (slot + 1));
            button.setTooltipText(title);
            // Capture the displayed command even if the session changes before the next refresh.
            button.setOnClickListener(v -> sendKey(key));
            int vector = getResources().getIdentifier(resource, "drawable", getPackageName());
            button.setImageResource(vector == 0 ? fallback : vector);
        }

        ImageButton key(LinearLayout row, String title, String resource, int fallback, int key) {
            ImageButton button = new ImageButton(DirectAudioActivity.this);
            bindKey(button, title, resource, fallback, key);
            boolean central = key == 'p' || key == 's';
            button.setImageTintList(android.content.res.ColorStateList.valueOf(central ? onAccent : ink));
            button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            button.setPadding(dp(3), dp(8), dp(3), dp(8));
            button.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x33000000 | ((central ? onAccent : ink) & 0xffffff)),
                    central ? shape(accent, 24) : null, shape(Color.WHITE, 24)));
            AppDialog.navigation(button, dark);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(48), central ? 1.3f : 1f);
            if (row.getChildCount() != 0) lp.setMarginStart(dp(3));
            row.addView(button, lp);
            return button;
        }

        DirectAudioService.Mix mix;

        SourceRow(int index) {
            slot = index;
            body = box(mixer, false);
            name = text(body, "", 15, ink);
            volume = new SeekBar(DirectAudioActivity.this);
            volume.setThumbTintList(android.content.res.ColorStateList.valueOf(accent));
            volume.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
            volume.setMax(100);
            body.addView(volume, -1, dp(48));
            micAction = button(body, "Add microphone", false, v -> {
                if (mix == null || !mix.direct) return;
                Intent command = new Intent(DirectAudioActivity.this, DirectAudioService.class)
                        .setAction("source.mic").putExtra("slot", slot).putExtra("source", mix.id);
                if (mix.microphone || mix.micPending) startService(command);
                else {
                    startService(new Intent(command).setAction("source.openMic"));
                    addMicrophone(command, mix.micHost);
                }
            });
            ((LinearLayout.LayoutParams)micAction.getLayoutParams()).bottomMargin = dp(6);
            levels = box(body, false);
            mediaGain = gainBar("Media", false);
            voiceGain = gainBar("Microphone", true);
            LinearLayout actions = box(body, true);
            mute = button(actions, "Mute", false, v -> {
                if (mix != null) {
                    mix.muted = !mix.muted;
                    mix.remember.run();
                    update(index, mix);
                }
            });
            speakers = button(actions, "Speakers", false, v -> route(index, mix));
            media = box(body, false);
            media.setPadding(0, dp(6), 0, 0);
            LinearLayout keys = box(media, true);
            keys.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
            keys.setBackground(shape(fill, 28));
            keys.setPadding(dp(3), dp(3), dp(3), dp(3));
            key(keys, "Previous", "transport_previous", android.R.drawable.ic_media_previous, 'b');
            key(keys, "Rewind", "transport_rewind", android.R.drawable.ic_media_rew, 'r');
            playback = key(keys, "Play", "transport_play", android.R.drawable.ic_media_play, 'p');
            key(keys, "Fast-forward", "transport_forward", android.R.drawable.ic_media_ff, 'f');
            key(keys, "Next", "transport_next", android.R.drawable.ic_media_next, 'n');
            details = key(keys, "Refresh media info", "media_refresh", android.R.drawable.ic_menu_rotate, '?');
            LinearLayout now = box(media, true);
            artwork = new ImageView(DirectAudioActivity.this);
            artwork.setVisibility(View.GONE);
            now.addView(artwork, dp(44), dp(44));
            track = text(now, "", 14, muted);
            track.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
            track.setPadding(dp(6), dp(4), 0, dp(6));
            Help.question(DirectAudioActivity.this, now, "media", accent);
            progress = new ProgressBar(DirectAudioActivity.this, null, android.R.attr.progressBarStyleHorizontal);
            progress.setMax(1000);
            progress.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
            progress.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            progress.setVisibility(View.GONE);
            media.addView(progress, -1, dp(8));
            volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                public void onStartTrackingTouch(SeekBar bar) {}
                public void onStopTrackingTouch(SeekBar bar) { if (mix != null) mix.remember.run(); }
                public void onProgressChanged(SeekBar bar, int value, boolean user) {
                    if (user && mix != null) {
                        mix.level = value;
                        update(index, mix);
                    }
                }
            });
        }

        void update(int index, DirectAudioService.Mix current) {
            mix = current;
            micAction.setVisibility(mix != null && mix.direct ? View.VISIBLE : View.GONE);
            if (mix != null && mix.direct) micAction.setText(mix.micPending ? "Cancel microphone"
                    : mix.microphone ? "Remove microphone" : "Add microphone");
            levels.setVisibility(mix != null && mix.microphone ? View.VISIBLE : View.GONE);
            if (mix != null && mix.microphone) {
                mediaGain.setProgress(mix.mediaLevel);
                voiceGain.setProgress(mix.micLevel);
            }
            body.setVisibility(mix == null ? View.GONE : View.VISIBLE);
            if (mix == null || !mix.controllable()) {
                artwork.setImageBitmap(null);
                artwork.setVisibility(View.GONE);
                track.setText("");
                last = null;
                media.setVisibility(View.GONE);
                if (mix == null) return;
            }
            media.setVisibility(mix.controllable() ? View.VISIBLE : View.GONE);
            details.setVisibility(mix.direct || mix.details ? View.VISIBLE : View.GONE);
            if (mix.controllable()) {
                if (showingPlay != mix.sourcePaused) {
                    showingPlay = mix.sourcePaused;
                    if (showingPlay) bindKey(playback, "Play", "transport_play", android.R.drawable.ic_media_play, 'p');
                    else bindKey(playback, "Pause", "transport_pause", android.R.drawable.ic_media_pause, 's');
                }
                NowPlaying info = mix.info;
                boolean timed = info != null && info.duration > 0 && info.position >= 0;
                progress.setVisibility(timed ? View.VISIBLE : View.GONE);
                if (timed) progress.setProgress((int)(1000.0 * info.currentPosition() / info.duration));
                String caption = info != null ? info.caption() : mix.direct || mix.details
                        ? "Reading source media…" : "Sharing device · Media details require an updated sender.";
                if (!caption.contentEquals(track.getText())) track.setText(caption);
                if (last != info) {
                    last = info;
                    artwork.setImageBitmap(info == null ? null : info.art);
                    artwork.setVisibility(info != null && info.art != null ? View.VISIBLE : View.GONE);
                }
            }
            String source = "Source " + (index + 1) + " · " + mix.name;
            name.setText(source + " · " + mix.level + "%" + (mix.muted ? " · Muted" : ""));
            volume.setContentDescription(source + " volume");
            volume.setProgress(mix.level);
            caption(mute, mix.muted ? "Unmute" : "Mute");
            speakers.setVisibility((mix.direct && !mix.hasTicket) || mix.bridge ? View.VISIBLE : View.GONE);
            caption(speakers, new String[]{"This device", "Here + PC", "Both devices", "Both + PC"}[mix.route]);
        }
    }

    private AppDialog speakerDialog(String title) {
        AppDialog dialog = new AppDialog(this);
        LinearLayout header = box(null, false);
        header.setPadding(dp(20), dp(14), dp(20), dp(6));
        text(header, title, 19, ink);
        text(header, "Some apps restrict audio duplication. If sound is missing, choose This device only.", 14, muted);
        dialog.setCustomTitle(header);
        return dialog;
    }

    private void route(int index, DirectAudioService.Mix mix) {
        if (mix == null) return;
        String both = "This device + sharing device (Android 13+)";
        String[] choices = mix.bridge ? new String[]{"This device only", "This device + PC", both, both + " + PC"}
                : new String[]{"This device only", both};
        speakerDialog("Speakers · Reconnect source " + (index + 1) + "?")
                .setSingleChoiceItems(choices, mix.bridge ? mix.route : mix.route / 2, (dialog, i) -> {
                    dialog.dismiss();
                    if (DirectAudioService.mixes[index] == mix && DirectAudioService.active)
                        startService(new Intent(this, DirectAudioService.class).setAction("route")
                                .putExtra("slot", index).putExtra("route", mix.bridge ? i : i * 2));
                }).setNegativeButton("Cancel", null).show();
    }

    private Button listenTab, shareTab, networkButton;
    private QrZoom inviteZoom;
    private boolean sharing, adbMode;
    private LinearLayout methods, adbPanel;
    private Button androidTab, adbTab, restart, transportButton;
    private TextView adbStatus;
    private boolean adding, showStats;
    private int shareMinutes, selectedSource;
    private static final String[] SOURCES = {"Media only", "Microphone only", "Media + microphone"};
    private Button sourceButton;
    private LinearLayout senderLevels, mediaLevel;

    private LinearLayout gain(boolean mic) {
        LinearLayout row = box(senderLevels, false);
        String label = mic ? "Microphone" : "Media";
        TextView caption = text(row, "", 15, muted);
        SeekBar slider = new SeekBar(this);
        slider.setContentDescription(label);
        slider.setMax(100);
        slider.setProgress(mic ? SenderMix.mic : SenderMix.media);
        caption.setText(label + " · " + slider.getProgress() + "%");
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int n, boolean user) {
                if (mic) SenderMix.mic = n; else SenderMix.media = n;
                caption.setText(label + " · " + n + "%");
            }
            public void onStartTrackingTouch(SeekBar bar) {}
            public void onStopTrackingTouch(SeekBar bar) {}
        });
        row.addView(slider, -1, dp(48));
        return row;
    }

    private void startSender(Intent grant) {
        pending = false;
        start(new Intent(this, DirectAudioService.class).setAction("send").putExtra("grant", grant)
                .putExtra("source", selectedSource)
                .putExtra("minutes", Math.max(0, shareMinutes)).putExtra("saved", shareMinutes < 0));
        selectedSource = SenderMix.MEDIA;
        caption(sourceButton, "Source · " + SOURCES[0]);
    }

    private long senderExpiry = -1, receiverExpiry = -1;
    private static final String[] CHANNELS = {"Stereo", "Mono mix", "Left only", "Right only"};
    private boolean tv, pending;
    private String previous, warning = "";
    private SharedPreferences prefs;

    static boolean isTV(Context c) {
        PackageManager pm = c.getPackageManager();
        return (c.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK)
                == Configuration.UI_MODE_TYPE_TELEVISION || pm.hasSystemFeature("amazon.hardware.fire_tv")
                || pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK);
    }

    static boolean audioFirst(Context c) {
        return c.getSharedPreferences("appearance", MODE_PRIVATE).getBoolean("simple", isTV(c));
    }

    static void setAudioFirst(Context c, boolean enabled) {
        c.getSharedPreferences("appearance", MODE_PRIVATE).edit().putBoolean("simple", enabled).apply();
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private GradientDrawable shape(int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(radius));
        d.setColor(color);
        return d;
    }

    private LinearLayout box(LinearLayout parent, boolean row) {
        LinearLayout view = new LinearLayout(this);
        view.setOrientation(row ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        if (row) view.setGravity(Gravity.CENTER_VERTICAL);
        if (parent != null) parent.addView(view, -1, -2);
        return view;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout view = box(null, false);
        view.setBackground(shape(cardColor, 24));
        view.setPadding(dp(16), dp(12), dp(16), dp(16));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(12);
        parent.addView(view, lp);
        return view;
    }

    private TextView text(LinearLayout parent, String message, int size, int color) {
        TextView view = new TextView(this);
        view.setText(message);
        view.setTextSize(size);
        view.setTextColor(color);
        if (size >= 19) view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setPadding(0, dp(4), 0, dp(6));
        parent.addView(view);
        return view;
    }

    private void group(LinearLayout parent, String title) {
        TextView label = text(parent, title, 15, accent);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        label.setPadding(0, dp(20), 0, dp(4));
    }

    private void heading(LinearLayout parent, String name, String key) {
        LinearLayout row = box(parent, true);
        text(row, name, 16, accent).setLayoutParams(new LinearLayout.LayoutParams(0,-2,1));
        Help.question(this, row, key, accent);
    }

    private void section(boolean shareSelected) {
        sharing = shareSelected;
        listenTab.setSelected(!sharing);
        shareTab.setSelected(sharing);
        style(listenTab, !sharing);
        style(shareTab, sharing);
        if (!DirectAudioService.active) {
            sender.setVisibility(sharing ? View.VISIBLE : View.GONE);
            receiver.setVisibility(sharing ? View.GONE : View.VISIBLE);
        }
    }

    private void style(Button b, boolean primary) {
        boolean focus = !tv && b.hasFocus() && !b.isInTouchMode();
        Palette.Action action = Palette.action(b.getText(), false);
        GradientDrawable d = shape(action != null ? action.surface(dark) : primary ? accent : fill, 1000);
        if (focus) d.setStroke(dp(3), dark ? Color.WHITE : 0xff053366);
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(((primary ? onAccent : accent) & 0xffffff) | 0x30000000), d, null));
        b.setTextColor(action != null ? action.ink(dark) : primary ? onAccent : ink);
        b.setAlpha(b.isEnabled() ? 1f : .45f);
    }

    private Button button(LinearLayout parent, String caption, boolean primary, View.OnClickListener action) {
        Button b = new Button(this);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setTranslationZ(0);
        b.setText(caption);
        b.setTextSize(15);
        b.setAllCaps(false);
        b.setSelected(primary);
        if (tv) AppDialog.navigation(b, dark);
        b.setOnFocusChangeListener((v, focus) -> style(b, b.isSelected()));
        b.setOnClickListener(action);
        style(b, primary);
        boolean row = parent.getOrientation() == LinearLayout.HORIZONTAL;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(row ? 0 : -1, -2, row ? 1 : 0);
        b.setMinHeight(dp(50));
        if (row && parent.getChildCount() > 0) lp.setMarginStart(dp(6));
        if (!row) lp.topMargin = dp(6);
        parent.addView(b, lp);
        return b;
    }

    @Override public void onCreate(Bundle bundle) {
        dark = Palette.dark(this);
        setTheme(dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        colors = new Palette(this, dark);
        accent = colors.accent;
        ink = colors.ink;
        muted = colors.muted;
        cardColor = colors.card;
        fill = colors.fill;
        onAccent = colors.onAccent;
        super.onCreate(bundle);
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        if (bundle != null) {
            shareMinutes = bundle.getInt("shareMinutes");
            selectedSource = bundle.getInt("pendingSource");
            pending = bundle.getBoolean("pending");
            adding = bundle.getBoolean("adding");
        }
        tv = isTV(this);
        prefs = getSharedPreferences("direct", MODE_PRIVATE);
        LinearLayout root = box(null, true);
        root.setBackgroundColor(colors.page);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        ScrollView scroll = new ScrollView(this);
        root.addView(scroll, new LinearLayout.LayoutParams(0, -1, 1));
        LinearLayout body = box(null, false);
        int h = dp(tv ? 40 : 16);
        body.setPadding(h, dp(tv ? 24 : 14), h, dp(32));
        scroll.addView(body, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_HORIZONTAL));
        scroll.addOnLayoutChangeListener((view, a,b,c,d,e,f,g,i) -> {
            int w = Math.min(dp(tv ? 860 : 620), c - a);
            if (w > 0 && body.getLayoutParams().width != w) {
                body.getLayoutParams().width = w;
                body.requestLayout();
            }
        });
        LinearLayout head = box(body, true);
        text(head, "Audio streaming", 22, ink)
                .setLayoutParams(new LinearLayout.LayoutParams(0,-2,1.35f));
        button(head, "Mirroring controls", false, v -> {
            startActivity(new Intent(this, MainActivity.class).putExtra("pcControls", true)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
        });
        status = text(body, "Use the same trusted Wi-Fi or VPN.", 15, accent);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        LinearLayout transport = box(body, true);
        pause = button(transport, "Pause", true, v -> command(DirectAudioService.paused ? "play" : "pause", -1));
        restart = button(transport, "Restart", false, v -> restart(false));
        restart.setTooltipText("Reopen audio output. Hold for connection options when available.");
        restart.setOnLongClickListener(v -> { restart(true); return true; });
        stop = button(transport, "Stop sharing", true, v -> {
            warning = "";
            startService(new Intent(this, DirectAudioService.class).setAction("stop").putExtra("screenStop", true));
        });
        add = button(body, "Add listener", false, v -> {
            if (DirectAudioService.receiving) {
                adding = !adding;
                if (!adding) clearInvite();
                ui.removeCallbacks(refresh);
                refresh.run();
                if (adding) invitation.requestFocus();
            } else command("add", -1);
        });
        diagnostics = button(body, "Show diagnostics", false, v -> {
            showStats = !showStats;
            diagnostics.setText(showStats ? "Hide diagnostics" : "Show diagnostics");
            updateHealth(DirectAudioService.receiving, DirectAudioService.ready);
        });
        healthPanel = card(body);
        networkInfo = text(healthPanel, "", 14, muted);
        captureInfo = text(healthPanel, "", 14, ink);
        for (int i = 0; i < healthSummary.length; i++) {
            int index = i;
            healthSummary[i] = button(healthPanel, "", false, v -> {
                TextView details = counters[index];
                details.setVisibility(details.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
                updateHealth(DirectAudioService.receiving, DirectAudioService.ready);
            });
            counters[i] = text(healthPanel, "", 14, ink);
            counters[i].setVisibility(View.GONE);
        }
        healthPanel.setVisibility(View.GONE);
        codecs = box(body, true);
        peers = box(body, true);
        codecs.setPadding(0, dp(6), 0, 0);
        peers.setPadding(0, dp(6), 0, 0);
        for (int i = 0; i < 2; i++) {
            final int index = i;
            codec[i] = button(codecs, "", false, v -> {
                boolean opus = (DirectAudioService.opusSources & (1 << index)) != 0;
                String next = opus ? "PCM" : "Opus";
                new AppDialog(this).setTitle("Switch source " + (index + 1) + " to " + next + "?")
                        .setMessage("This source will reconnect briefly. "
                                + (opus ? "PCM is lossless and uses more data." : "Opus uses 192 kbps for one source or 128 kbps per source for two."))
                        .setPositiveButton("Switch", (d, which) -> command(opus ? "pcm" : "opus", index))
                        .setNegativeButton("Cancel", null).show();
            });
            disconnect[i] = button(peers, "", false, v -> command("remove", index));
        }
        mixer = card(body);
        heading(mixer, "Audio mixer", "mixer");
        for (int i = 0; i < 2; i++) sources[i] = new SourceRow(i);
        mixer.setVisibility(View.GONE);
        senderLevels = card(body);
        text(senderLevels, "Microphone shared with all listeners", 16, muted);
        gain(true);
        mediaLevel = gain(false);
        senderLevels.setVisibility(View.GONE);
        tabs = box(body, true);
        listenTab = button(tabs, "Listen", false, v -> section(false));
        shareTab = button(tabs, "Share", false, v -> section(true));
        image = new ImageView(this);
        inviteZoom = new QrZoom(this, image);
        image.setContentDescription("Private audio invitation");
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setVisibility(View.GONE);
        if (tv) {
            int size = Math.min(dp(330), getResources().getDisplayMetrics().widthPixels * 2 / 5);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.setMarginEnd(dp(36));
            root.addView(image, lp);
            addSender(body);
            addReceiver(body);
        } else {
            addReceiver(body);
            addSender(body);
            sender.addView(image, -1, dp(255));
        }
        section(bundle != null ? bundle.getBoolean("sharing", tv) : tv && !getIntent().getBooleanExtra("showListen",false));
        selectMethod(bundle != null && bundle.getBoolean("adbMode"));
        LinearLayout extras = card(body);
        LinearLayout settings = box(null, false);
        button(extras, "Extra · App preferences", false, v ->
                settings.setVisibility(settings.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE));
        extras.addView(settings, -1, -2);
        settings.setVisibility(View.GONE);
        button(extras, Palette.label(this), false, v -> Palette.choose(this, () -> false));
        Switch first = colors.toggle(this);
        first.setText("Open Audio streaming at launch");
        first.setTextColor(ink);
        first.setChecked(audioFirst(this));
        first.setOnCheckedChangeListener((v,on) -> setAudioFirst(this, on));
        switchRow(settings, first, null);
        text(settings, "When off, the app opens Mirroring controls.", 14, muted);
        group(settings, "Audio processing");
        Switch clicks = colors.toggle(this);
        clicks.setText("Reduce crackling");
        clicks.setTextColor(ink);
        clicks.setChecked(prefs.getBoolean("clicks", false));
        clicks.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean("clicks", on).apply();
            DirectAudioService.reduceClicks = on;
        });
        switchRow(settings, clicks, "clicks");
        Switch sync = colors.toggle(this);
        sync.setText("Automatic synchronization");
        sync.setTextColor(ink);
        sync.setChecked(prefs.getBoolean("autoSync", true));
        sync.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean("autoSync", on).apply();
            DirectAudioService.autoSync = on;
        });
        switchRow(settings, sync, "sync");
        option(settings, "Sync once after connecting", "startupSync", true, "startupSync");
        option(settings, "Periodic synchronization", "periodicSync", true, "periodicSync");
        int[] intervals = AudioRecovery.Periodic.MINUTES;
        String[] times = new String[intervals.length];
        for (int i = 0; i < times.length; i++) times[i] = intervals[i] + " minutes";
        int current = AudioRecovery.Periodic.interval(prefs.getInt("periodicMinutes", 7));
        button(settings, "Check interval · " + current + " minutes", false, v -> {
            int selected = java.util.Arrays.binarySearch(intervals, AudioRecovery.Periodic.interval(
                    prefs.getInt("periodicMinutes", 7)));
            new AppDialog(this).setTitle("Periodic synchronization interval")
                    .setSingleChoiceItems(times, selected, (dialog, index) -> {
                        prefs.edit().putInt("periodicMinutes", intervals[index]).apply();
                        caption((Button)v, "Check interval · " + times[index]);
                        dialog.dismiss();
                    }).setNegativeButton("Cancel", null).show();
        });
        transportButton = button(settings, transportLabel(), false, v -> chooseTransport());
        option(settings, "Switch to PCM if Opus fails", "pcmFallback", false);
        group(settings, "Media controls");
        option(settings, "Direct media controls", "mediaTcp", true, "mediaTcp");
        option(settings, "Use paired Wireless debugging for Android capture media info", "captureAdbInfo", true);
        option(settings, "Allow listeners to pause shared media", "mediaKeys", true);
        option(settings, "Allow remote media controls on new Android capture connections", "remoteMedia", false);
        heading(settings, "Interruptions", "interrupt");
        option(settings, "Pause source when interrupted", "interrupt", true);
        option(settings, "Pause source when listener stops", "pauseStop", true);
        option(settings, "Resume after temporary interruptions", "resume", false);
        group(settings, "Connection recovery");
        option(settings, "Reconnect stalled ADB capture", "stallRecovery", true);
        option(settings, "Restore interrupted playback · ADB and saved bridges", "recover", false);
        heading(settings, "Background playback", "awake");
        Switch awake = colors.toggle(this);
        awake.setText("Keep CPU awake during a stream");
        awake.setTextColor(ink);
        awake.setChecked(prefs.getBoolean("awake", true));
        awake.setOnCheckedChangeListener((v,on) -> prefs.edit().putBoolean("awake", on).apply());
        switchRow(settings, awake, null);
        Switch wifi = colors.toggle(this);
        wifi.setText("Low-latency Wi-Fi while listening");
        wifi.setTextColor(ink);
        wifi.setChecked(prefs.getBoolean("wifiLatency", false));
        wifi.setOnCheckedChangeListener((v,on) -> prefs.edit().putBoolean("wifiLatency", on).apply());
        switchRow(settings, wifi, null);
        text(settings, "Applies next session. Wi-Fi mode needs the screen on and the app in front. May use more battery.", 14, muted);
        button(extras, "Backup and restore", false, v -> SettingsBackup.show(this));
        button(extras, "FAQ & Help", false, v -> Help.faq(this));
        batteryStatus = text(settings, "", 14, muted);
        button(settings, "Battery and app settings", false, v -> batterySettings());
        if (Build.VERSION.SDK_INT >= 30) showLastExit(settings);
        setContentView(root);
        Palette.styleBars(this, colors.page, !dark);
        if (tv) AppDialog.navigation(root, dark);
        if (tv && sharing) (adbMode ? adbTab : send).requestFocus();
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 23);
    }

    private void captureCaption() {
        CapturePcm.Mode mode = CapturePcm.Mode.from(prefs.getString("captureMode", ""));
        captureButton.setText("Capture · " + mode.label);
    }

    private void addSender(LinearLayout body) {
        sender = card(body);
        methods = box(sender, true);
        androidTab = button(methods, "Android capture", true, v -> selectMethod(false));
        adbTab = button(methods, "ADB capture", false, v -> selectMethod(true));
        networkButton = button(sender, "Network · " + ShareNetwork.LABELS[ShareNetwork.mode(this)], false, null);
        networkButton.setOnClickListener(v -> new AppDialog(this).setTitle("Sharing network")
                .setSingleChoiceItems(new String[]{"Automatic · prefer LAN, then VPN", "Wi-Fi or Ethernet only",
                        "VPN only"},
                        ShareNetwork.mode(this), (d, index) -> {
                            prefs.edit().putInt(ShareNetwork.KEY, index).apply();
                            caption(networkButton, "Network · " + ShareNetwork.LABELS[index]);
                            d.dismiss();
                        }).setNegativeButton("Cancel", null).show());
        adbPanel = box(sender, false);
        addAdbSetup();
        share = box(sender, false);
        heading(share, "Device → Device  ·  Device → PC", "capture");
        text(share, "Keep local speakers playing. Adjust volume on each device separately.", 14, muted);
        sourceButton = button(share, "Source · " + SOURCES[selectedSource], false, v ->
                new AppDialog(this).setTitle("Share with all listeners")
                        .setItems(SOURCES, (dialog, index) -> {
                            selectedSource = index;
                            caption(sourceButton, "Source · " + SOURCES[index]);
                        }).setNegativeButton("Cancel", null).show());
        captureButton = button(share, "", false, v -> {
            CapturePcm.Mode[] modes = CapturePcm.Mode.values();
            String[] options = new String[modes.length];
            for (int i = 0; i < modes.length; i++)
                options[i] = modes[i].label + " · " + modes[i].description;
            new AppDialog(this).setTitle("Capture on this device")
                    .setItems(options, (dialog, index) -> {
                        prefs.edit().putString("captureMode", modes[index].name()).apply();
                        captureCaption();
                    }).setNegativeButton("Cancel", null).show();
        });
        captureCaption();
        savedReceiver = box(share, false);
        send = button(share, "Start sharing", tv, v -> beginSharing(0));
        button(share, "Pair and remember receiver", false, v ->
            new AppDialog(this).setTitle(receiverExpiry > 0 ? "Replace paired receiver" : "Remember one receiver")
                .setItems(AudioPair.LABELS, (dialog, index) -> beginSharing(AudioPair.MINUTES[index]))
                .setNegativeButton("Cancel", null).show());
        text(share, "Keep invitations private. Pair only your own devices.", 14, muted);
        copy = button(sender, "Copy one-time invite", false, v -> {
            String secret = DirectAudioService.invitation;
            if (secret.isEmpty()) return;
            ClipData clip = ClipData.newPlainText("Private audio invite", secret);
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
            clip.getDescription().setExtras(extras);
            getSystemService(ClipboardManager.class).setPrimaryClip(clip);
            Toast.makeText(this, "Invite copied", Toast.LENGTH_SHORT).show();
        });
    }

    @Override protected void onSaveInstanceState(Bundle bundle) {
        bundle.putBoolean("sharing", sharing);
        bundle.putBoolean("adbMode", adbMode);
        bundle.putInt("shareMinutes", shareMinutes);
        if (pending) bundle.putInt("pendingSource", selectedSource);
        bundle.putBoolean("pending", pending);
        bundle.putBoolean("adding", adding);
        super.onSaveInstanceState(bundle);
    }

    private void beginSharing(int minutes) {
        if (pending || DirectAudioService.active) return;
        if (selectedSource != SenderMix.MEDIA) {
            new AppDialog(this).setTitle("Share your microphone?")
                    .setMessage("All connected listeners, including anyone who joins later, will hear your microphone until you stop sharing. Use headphones to avoid echo.")
                    .setPositiveButton("Share", (d, i) -> requestCapture(minutes))
                    .setNegativeButton("Cancel", null).show();
            return;
        }
        requestCapture(minutes);
    }

    private void requestCapture(int minutes) {
        shareMinutes = minutes;
        pending = true;
        warning = "";
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) consent();
        else requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, RECORD);
    }

    private void savedControls(boolean sending) {
        long expiry = AudioPair.expiry(this, sending);
        if (expiry == (sending ? receiverExpiry : senderExpiry)) return;
        if (sending) {
            receiverExpiry = expiry;
            caption(send, expiry == 0 ? "Start sharing" : "Share with a new device");
        } else senderExpiry = expiry;
        LinearLayout group = sending ? savedReceiver : savedSender;
        group.removeAllViews();
        if (expiry == 0) return;
        String peer = sending ? "receiver" : "sender";
        text(group, "Saved " + peer + " until " + (expiry == Long.MAX_VALUE ? "removed"
                : java.text.DateFormat.getDateTimeInstance(3,3).format(new java.util.Date(expiry))), 14, accent);
        button(group, sending ? "Share with paired device" : "Listen to saved sender", true, v -> {
            if (sending) beginSharing(-1);
            else start(new Intent(this, DirectAudioService.class).setAction("receive").putExtra("saved", true));
        });
        button(group, sending ? "Forget receiver" : "Forget sender", false, v -> new AppDialog(this)
                .setTitle("Forget saved " + peer + "?").setMessage("You’ll need another pairing code to reconnect.")
                .setPositiveButton("Forget", (dialog, which) -> {
                    AudioPair.forget(this, sending);
                    savedControls(sending);
                }).setNegativeButton("Cancel", null).show());
    }

    private void command(String action, int index) {
        if (DirectAudioService.active)
            startService(new Intent(this, DirectAudioService.class).setAction(action).putExtra("slot", index));
    }

    private void clearInvite() {
        invitation.setText("");
        invitation.setError(null);
        scanFeedback.setVisibility(View.GONE);
    }

    private void listen(String value, int minutes) {
        listen(value, minutes, false, false);
    }

    private void listen(String value, int minutes, boolean speakers, boolean duplicate) {
        Intent request = new Intent(this, DirectAudioService.class)
                .putExtra("invite", value).putExtra("minutes", minutes).putExtra("pcSpeakers", speakers)
                .putExtra("tvSpeakers", duplicate);
        if (adding) {
            startService(request.setAction("add"));
            adding = false;
        } else start(request.setAction("receive"));
        clearInvite();
    }

    private void addReceiver(LinearLayout body) {
        receiver = card(body);
        connect = box(receiver, false);
        heading(connect, "Device → Device", "direct");
        savedSender = box(connect, false);
        LinearLayout via = box(null, false);
        heading(via, "ADB capture", "adbListen");
        LinearLayout routes = box(via, true);
        Button local = button(routes, "On this device", false, v -> localAdb());
        local.setOnLongClickListener(v -> {
            chooseTransport();
            return true;
        });
        savedBridge = button(routes, "Via PC bridge", false, v -> {
            if (SavedBridge.exists(this)) bridgeChoice(null, false);
            else new AppDialog(this).setTitle("Via PC bridge")
                    .setMessage("On Linux open General → Audio → PC audio bridge. Start the bridge and scan the code on the sharing device or PC. You can also paste its invite here.")
                    .setPositiveButton("OK", null).show();
        });
        forgetBridge = button(via, "Forget bridge", false, v -> forgetBridge());
        text(connect, "Scan or paste an invite from a device or PC bridge.", 14, muted);
        LinearLayout input = box(connect, true);
        invitation = new EditText(this);
        if (accent == 0xffffffff) {
            invitation.setTextColor(ink);
            invitation.setHintTextColor(muted);
            invitation.setBackgroundTintList(android.content.res.ColorStateList.valueOf(accent));
        }
        invitation.setHint("Paste the sender’s invite");
        invitation.setTextSize(16);
        invitation.setSingleLine(true);
        invitation.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        invitation.setSaveEnabled(false);
        input.addView(invitation, new LinearLayout.LayoutParams(0, dp(54), 1));
        camera = new ImageButton(this);
        camera.setContentDescription("Scan audio invite with camera");
        camera.setImageResource(android.R.drawable.ic_menu_camera);
        camera.setColorFilter(accent);
        camera.setBackground(shape(fill, 12));
        camera.setVisibility(getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)
                ? View.VISIBLE : View.GONE);
        camera.setOnClickListener(v -> {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scan();
            else requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA);
        });
        LinearLayout.LayoutParams cameraSize = new LinearLayout.LayoutParams(dp(50), dp(50));
        cameraSize.setMarginStart(dp(6));
        input.addView(camera, cameraSize);
        scanFeedback = text(connect, "", 14, accent);
        scanFeedback.setVisibility(View.GONE);
        connect.setPadding(0, 0, 0, dp(6));
        heading(receiver, "Playback mode", "quality");
        LinearLayout options = box(receiver, true);
        latency = button(options, "Low latency", false, v -> choose(QualityPcm.Mode.LOW));
        latency.setPadding(0,0,0,0);
        latency.setSingleLine(true);
        latency.setAutoSizeTextTypeUniformWithConfiguration(10, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        quality = button(options, "Quality", false, v -> choose(QualityPcm.Mode.QUALITY));
        LinearLayout more = box(receiver, true);
        more.setPadding(0, dp(6), 0, 0);
        cinema = button(more, "Cinema", false, v -> choose(QualityPcm.Mode.CINEMA));
        stability = button(more, "Adaptive", false, v -> choose(QualityPcm.Mode.ADAPTIVE));
        channel = button(receiver, "", false, v -> new AppDialog(this)
                .setTitle("Listen through both speakers")
                .setItems(CHANNELS, (dialog, index) -> selectChannel(index))
                .setNegativeButton("Cancel", null).show());
        selectChannel(prefs.getInt("channels", ListeningPcm.STEREO));
        String[] rates = {"Auto", "96 kbps", "128 kbps", "192 kbps"};
        int choice = prefs.getInt("opusChoice", 0);
        Button bitrate = button(receiver, "ADB Opus · " + rates[AdaptiveOpus.fixed(choice) == 0 ? 0 : choice], false, null);
        bitrate.setOnClickListener(v -> new AppDialog(this)
                .setTitle("ADB Opus · Next session")
                .setItems(rates, (dialog, index) -> {
                    prefs.edit().putInt("opusChoice", index).apply();
                    bitrate.setText("ADB Opus · " + rates[index]);
                    Toast.makeText(this, "Applies next session. Two sources use at most 128 kbps each.", Toast.LENGTH_LONG).show();
                }).setNegativeButton("Cancel", null).show());
        info = text(receiver, "", 14, muted);
        choose(DirectAudioService.savedMode(prefs));
        synchronization = box(receiver, false);
        heading(synchronization, "Synchronization", "syncNow");
        syncNow = button(synchronization, "Sync now", false, v -> {
            int live = DirectAudioService.ready;
            if (live == 3) {
                new AppDialog(this).setTitle("Clear queued audio for which source?")
                        .setItems(new String[]{"Source 1", "Source 2"}, (d, index) -> command("catchUp", index))
                        .setNegativeButton("Cancel", null).show();
            } else if (live != 0) command("catchUp", live == 1 ? 0 : 1);
        });
        syncNow.setTooltipText("Skip queued audio and resume live");
        receive = button(receiver, "Connect", true, v -> {
            String value = invitation.getText().toString().trim();
            try {
                AudioInvite code = new AudioInvite(value);
                if (adding && code.minutes != 0) {
                    invitation.setError("Use Start sharing on the second sender for a one-time invite.");
                    return;
                }
                if (code.bridge) {
                    if (code.enroll && (adding || SavedBridge.exists(this))) {
                        invitation.setError("Forget the previous bridge and stop playback before pairing.");
                        return;
                    }
                    bridgeChoice(value, code.enroll);
                    return;
                }
                if (code.minutes == 0) listen(value, 0);
                else new AppDialog(this).setTitle("Remember this sender?")
                        .setMessage((code.minutes == AudioPair.UNTIL_REMOVED ? "Save until removed" : "Save for " + AudioPair.label(code.minutes))
                                + " and replace any previously saved sender. Reconnect only when you choose Listen to saved sender.")
                        .setPositiveButton("Save and listen", (dialog, which) -> listen(value, code.minutes))
                        .setNegativeButton("Cancel", null).show();
            } catch (IOException e) { invitation.setError(e.getMessage()); }
        });
        receiver.removeView(receive);
        connect.addView(receive);
        boolean first = SavedBridge.exists(this);
        LinearLayout.LayoutParams group = new LinearLayout.LayoutParams(-1, -2);
        if (first) group.bottomMargin = dp(6);
        else group.topMargin = dp(6);
        connect.addView(via, first ? 0 : -1, group);
        bridgeSection = via;

    }

    private void selectChannel(int index) {
        if (index < 0 || index >= CHANNELS.length) index = ListeningPcm.STEREO;
        channel.setText("Channels · " + CHANNELS[index]);
        prefs.edit().putInt("channels", index).apply();
        DirectAudioService.channels = index;
    }

    private void bridgeChoice(String code, boolean enroll) {
        speakerDialog(enroll ? "Save this PC bridge until revoked?" : "PC audio bridge")
                .setItems(new String[]{"This device only", "This device + PC speakers",
                        "This device + sharing device (Android 13+)", "This device + sharing device (Android 13+) + PC"}, (dialog, index) -> {
                    boolean pc = (index & 1) != 0, tvAudio = index >= 2;
                    if (code != null) listen(code, 0, pc, tvAudio);
                    else start(new Intent(this, DirectAudioService.class).setAction("receive")
                            .putExtra("savedBridge", true).putExtra("pcSpeakers", pc).putExtra("tvSpeakers", tvAudio));
                }).setNegativeButton("Cancel", null).show();
    }

    private void forgetBridge() {
        new AppDialog(this).setTitle("Forget bridge?")
                .setMessage("Remove access from this device and revoke it on the PC if reachable.")
                .setPositiveButton("Forget", (dialog, which) -> {
                    forgetBridge.setEnabled(false);
                    savedBridge.setEnabled(false);
                    new Thread(() -> {
                        boolean revoked = SavedBridge.forget(getApplicationContext());
                        runOnUiThread(() -> {
                            forgetBridge.setEnabled(true);
                            savedBridge.setEnabled(true);
                            warning = revoked ? "Bridge revoked." : "Forgot on this device. Revoke the bridge on the PC too.";
                        });
                    }).start();
                }).setNegativeButton("Cancel", null).show();
    }

    private void switchRow(LinearLayout parent, Switch control, String help) {
        LinearLayout row = box(null, true);
        row.setBackground(shape(fill, 12));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(6);
        parent.addView(row, params);
        // Keep the entire row tappable when there is no separate help action.
        control.setPaddingRelative(dp(12), dp(8), help == null ? dp(48) : 0, dp(8));
        control.setMinHeight(dp(56));
        row.addView(control, new LinearLayout.LayoutParams(0, -2, 1));
        if (help != null) Help.question(this, row, help, accent);
    }

    private void option(LinearLayout parent, String label, String key, boolean fallback) {
        option(parent, label, key, fallback, null);
    }

    private void option(LinearLayout parent, String label, String key, boolean fallback, String help) {
        Switch check = colors.toggle(this);
        check.setText(label);
        check.setChecked(prefs.getBoolean(key, fallback));
        check.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean(key, on).apply());
        switchRow(parent, check, help);
    }

    private void restart(boolean details) {
        if (!DirectAudioService.receiving) {
            command("restart", -1);
            return;
        }
        int live = DirectAudioService.ready;
        if (live == 3) {
            new AppDialog(this).setTitle("Restart which source?")
                    .setItems(new String[]{"Source 1", "Source 2"}, (d, index) -> restartSource(index, details))
                    .setNegativeButton("Cancel", null).show();
        } else if (live != 0) restartSource(live == 1 ? 0 : 1, details);
    }

    private void restartSource(int index, boolean details) {
        boolean reusable = (DirectAudioService.reconnectable & (1 << index)) != 0;
        if (!details) {
            command("restart", index);
            return;
        }
        new AppDialog(this).setTitle("Restart audio")
                .setItems(reusable ? new String[]{"Clear buffer and resume live", "Reconnect to source"} : new String[]{"Clear buffer and resume live"},
                        (d, choice) -> command(choice == 0 ? "catchUp" : "reconnect", index))
                .setNegativeButton("Cancel", null).show();
    }

    private String transportLabel() {
        return "Audio transport · " + (prefs.getBoolean("audioTcp", true) ? "Direct TCP" : "Via ADB");
    }

    private void chooseTransport() {
        LinearLayout form = box(null, false);
        form.setPadding(dp(16), dp(8), dp(16), dp(8));
        heading(form, "Audio transport", "audioTcp");
        text(form, "Applies when this device next listens using ADB capture.", 14, muted);
        RadioGroup choices = new RadioGroup(this);
        form.addView(choices, -1, -2);
        RadioButton direct = new RadioButton(this);
        direct.setText("Direct TCP (recommended)");
        RadioButton adb = new RadioButton(this);
        adb.setText("Via ADB");
        for (RadioButton choice : new RadioButton[]{direct, adb}) {
            choice.setId(View.generateViewId());
            choices.addView(choice, -1, -2);
        }
        boolean tcp = prefs.getBoolean("audioTcp", true);
        choices.check(tcp ? direct.getId() : adb.getId());
        Switch fallback = colors.toggle(this);
        fallback.setText("Fall back to ADB transport");
        switchRow(form, fallback, "adbFallback");
        // Preserve the opt-in while Via ADB makes fallback inapplicable.
        boolean[] pending = {TcpAudio.allowFallback(this)};
        fallback.setEnabled(tcp);
        fallback.setChecked(tcp && pending[0]);
        fallback.setAlpha(tcp ? 1f : .45f);
        choices.setOnCheckedChangeListener((group, id) -> {
            boolean enabled = id == direct.getId();
            if (!enabled) pending[0] = fallback.isChecked();
            fallback.setEnabled(enabled);
            fallback.setAlpha(enabled ? 1f : .45f);
            fallback.setChecked(enabled && pending[0]);
        });
        ScrollView scroll = new ScrollView(this);
        scroll.addView(form);
        new AppDialog(this).setView(scroll)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (dialog, which) -> {
                    SharedPreferences.Editor edit = prefs.edit().putBoolean("audioTcp", direct.isChecked());
                    if (direct.isChecked()) edit.putBoolean("adbFallback", fallback.isChecked());
                    edit.apply();
                    caption(transportButton, transportLabel());
                }).show();
    }

    private void selectMethod(boolean adb) {
        adbMode = adb;
        adbTab.setSelected(adb);
        androidTab.setSelected(!adb);
        style(adbTab, adb);
        style(androidTab, !adb);
        adbPanel.setVisibility(adb ? View.VISIBLE : View.GONE);
        share.setVisibility(adb ? View.GONE : View.VISIBLE);
    }

    private void offerMicrophone() {
        if (pending || DirectAudioService.active) return;
        section(true);
        selectMethod(true);
        selectedSource = SenderMix.MIC;
        caption(sourceButton, "Source · " + SOURCES[selectedSource]);
        beginSharing(0);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    private void addAdbSetup() {
        heading(adbPanel, "Set up this sharing device", "adbsetup");
        button(adbPanel, "Share microphone", false, v -> offerMicrophone());
        text(adbPanel, "Use a fresh invite per listener. Choose ADB media + microphone on the listener to mix both.", 14, muted);
        text(adbPanel, "1. Open Settings → About. If Developer options are hidden, select Build number or the device name seven times.", 15, ink);
        button(adbPanel, "Open device settings", false, v -> settings(Settings.ACTION_DEVICE_INFO_SETTINGS));
        text(adbPanel, "2. Enable Wireless debugging if available. For legacy ADB, enable USB or ADB debugging and approve only your own devices.", 15, ink);
        button(adbPanel, "Open developer options", false, v -> settings(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        text(adbPanel, "3. Pair from the listening device, or manage ADB here. Port 5555 is unencrypted. Use only a trusted private network.", 15, ink);
        adbStatus = text(adbPanel, "Some devices already open port 5555 when debugging is enabled.", 14, accent);
        button(adbPanel, "Manage ADB ports", false, v -> new AdbSetup(this, null, this::start));
        button(adbPanel, "Check port 5555", false, v -> checkPort());
        heading(adbPanel, "Listen on another device", "bridge");
        text(adbPanel, "Scan this address in Audio streaming → Listen on the listening device, or start a PC bridge on Linux. Keep this device awake for the authorization prompt.", 14, muted);
        button(adbPanel, "Show address QR", true, v -> addressQr());
    }

    private void settings(String action) {
        try { startActivity(new Intent(action)); }
        catch (RuntimeException unavailable) {
            try { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
            catch (RuntimeException missing) { adbStatus.setText("Open Settings with your remote."); }
        }
    }

    private void checkPort() {
        adbStatus.setText("Checking this device…");
        new Thread(() -> {
            boolean open = LocalAdb.available(this, null);
            runOnUiThread(() -> adbStatus.setText(open
                    ? "Local port 5555 is open. Verify access from the listening device or PC."
                    : "Local port closed or blocked. Try Wireless debugging, or use adb tcpip 5555 from an authorized USB connection."));
        }, "adb-port").start();
    }

    private void addressQr() {
        try {
            String address = DirectAudioService.localAddress(this).getHostAddress();
            ImageView qr = new ImageView(this);
            new QrZoom(this, qr);
            qr.setImageBitmap(ScanActivity.renderCode("cpyadb/" + address));
            qr.setAdjustViewBounds(true);
            qr.setMaxHeight(getResources().getDisplayMetrics().heightPixels / 2);
            new AppDialog(this).setTitle(address).setView(qr)
                    .setMessage("Address only. Choose the connection method on the listening device.")
                    .setPositiveButton("Close", null).show();
        } catch (Exception offline) { adbStatus.setText("Connect to a private Wi-Fi or Ethernet network."); }
    }

    private void localAdb() {
        SharingDevices.show(this, prefs, (ip, port, legacy) -> new AdbSetup(this, ip, port, legacy, this::start));
    }

    private void localAdb(String addressText) {
        new AdbSetup(this, addressText, this::start);
    }

    private void choose(QualityPcm.Mode selected) {
        prefs.edit().putBoolean("quality", selected != QualityPcm.Mode.LOW)
                .putBoolean("cinema", selected == QualityPcm.Mode.CINEMA)
                .putBoolean("stability", selected == QualityPcm.Mode.ADAPTIVE).apply();
        DirectAudioService.mode = selected;
        latency.setSelected(selected == QualityPcm.Mode.LOW);
        quality.setSelected(selected == QualityPcm.Mode.QUALITY);
        cinema.setSelected(selected == QualityPcm.Mode.CINEMA);
        stability.setSelected(selected == QualityPcm.Mode.ADAPTIVE);
        for (Button b : new Button[]{latency, quality, cinema, stability}) style(b, b.isSelected());
        info.setText(selected == QualityPcm.Mode.CINEMA ? "Cinema · 150 ms reserve"
                : selected == QualityPcm.Mode.ADAPTIVE ? "60–650 ms buffer · Auto adjusts ADB Opus bitrate when needed. Rate changes briefly reconnect audio."
                : "Buffer · " + selected.minMs + "–" + selected.maxMs + " ms");
    }

    private TextView batteryStatus;
    private void batterySettings() {
        for (Intent intent : new Intent[]{
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())),
                new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                new Intent(Settings.ACTION_APPLICATION_SETTINGS)}) {
            try { startActivity(intent); return; } catch (RuntimeException ignored) {}
        }
        Toast.makeText(this, "This device has no accessible battery settings.", Toast.LENGTH_LONG).show();
    }

    private void showLastExit(LinearLayout parent) {
        try {
            List<ApplicationExitInfo> exits = getSystemService(ActivityManager.class)
                    .getHistoricalProcessExitReasons(getPackageName(), 0, 1);
            if (exits.isEmpty()) return;
            ApplicationExitInfo exit = exits.get(0);
            String reason;
            switch (exit.getReason()) {
                case ApplicationExitInfo.REASON_LOW_MEMORY: reason = "Android reclaimed memory"; break;
                case ApplicationExitInfo.REASON_ANR: reason = "app stopped responding"; break;
                case ApplicationExitInfo.REASON_CRASH:
                case ApplicationExitInfo.REASON_CRASH_NATIVE: reason = "app crashed"; break;
                default: return;
            }
            text(parent, "Last process exit · " + reason + " · " +
                    java.text.DateFormat.getDateTimeInstance(3,3).format(new java.util.Date(exit.getTimestamp())), 14, muted);
        } catch (RuntimeException unavailable) { /* Fire OS may omit this API. */ }
    }

    private String pendingWireless;

    private void start(Intent intent) {
        if (adding && "receive".equals(intent.getAction())) {
            startService(intent.setAction("add"));
            adding = false;
            clearInvite();
            return;
        }
        pendingWireless = intent.getBooleanExtra("adbWireless", false) ? intent.getStringExtra("tvAddress") : null;
        warning = "";
        try { startForegroundService(intent); }
        catch (RuntimeException e) { warning = "Android declined to start direct audio."; }
    }

    private void addMicrophone(Intent command, String host) {
        LinearLayout form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(dp(20), dp(8), dp(20), 0);
        EditText code = new EditText(this);
        code.setHint("Paste microphone invite");
        code.setSaveEnabled(false);
        code.setContentDescription("Microphone invite");
        code.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        form.addView(code, -1, -2);
        if (getPackageManager().hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY))
            button(form, "Scan microphone QR", false, v -> scanMicrophone(code));
        AlertDialog dialog = new AppDialog(this).setTitle("Add microphone")
                .setMessage("Approve Share on the sending device, then scan or paste its invite. If it didn’t open, choose Share → ADB capture → Share microphone.")
                .setView(form).setNegativeButton("Cancel", null).setPositiveButton("Add", null).show();
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(v -> {
            String ticket = code.getText().toString().trim();
            try {
                AudioInvite invite = new AudioInvite(ticket);
                if (invite.bridge || invite.minutes != 0 || !invite.address.equals(LocalAdb.address(host)))
                    throw new IOException();
                startService(command.putExtra("micInvite", ticket));
                dialog.dismiss();
            } catch (IOException invalid) {
                code.setError("Use a fresh invite from this device.");
            }
        });
    }

    private static final int MIC_SCAN = 126, MIC_CAMERA = 127;
    private EditText microphoneTicket;
    void scanMicrophone(EditText field) {
        microphoneTicket = field;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startActivityForResult(new Intent(this, ScanActivity.class), MIC_SCAN);
        else requestPermissions(new String[]{Manifest.permission.CAMERA}, MIC_CAMERA);
    }

    private void scan() { startActivityForResult(new Intent(this, ScanActivity.class), SCAN); }

    private void consent() {
        if (selectedSource == SenderMix.MIC) { startSender(null); return; }
        try {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            Intent grant = Build.VERSION.SDK_INT >= 34
                    ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    : manager.createScreenCaptureIntent();
            startActivityForResult(grant, CAPTURE);
        } catch (RuntimeException e) {
            pending = false;
            warning = "Android playback capture is unavailable on this device.";
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] results) {
        super.onRequestPermissionsResult(code, names, results);
        boolean ok = results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED;
        if (code == MIC_CAMERA) {
            if (ok && microphoneTicket != null) scanMicrophone(microphoneTicket);
            else microphoneTicket = null;
        } else if (code == CAMERA) {
            if (ok) scan(); else invitation.setError("Camera denied. Paste the invite instead.");
        } else if (code == RECORD) {
            if (ok) consent();
            else { pending = false; warning = "Allow audio recording to share media."; }
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (AppLog.result(this, request, result, data)) return;
        if (SettingsBackup.result(this, request, result, data)) return;
        if (request == MIC_SCAN) {
            if (microphoneTicket != null && result == RESULT_OK && data != null)
                microphoneTicket.setText(data.getStringExtra("invite"));
            microphoneTicket = null;
            return;
        }
        if (request == CAPTURE) {
            pending = false;
            if (result == RESULT_OK && data != null)
                startSender(data);
            else warning = "Capture cancelled or unavailable.";
        } else if (request == SCAN && result == RESULT_OK && data != null) {
            String value = data.getStringExtra("invite");
            if (value == null) return;
            if (value.startsWith("cpyadb/")) {
                if (!adding && DirectAudioService.active) { invitation.setError("Stop audio first."); return; }
                try { localAdb(LocalAdb.address(value.substring(7)).getHostAddress()); }
                catch (IOException invalid) { invitation.setError(invalid.getMessage()); }
                return;
            }
            try { new AudioInvite(value); }
            catch (IOException e) { invitation.setError(e.getMessage()); return; }
            invitation.setText(value);
            invitation.setError(null);
            scanFeedback.setText((value.startsWith("cpyb/") || value.startsWith("cpyr/")) ? "PC bridge · Tap Connect to choose speakers"
                    : "Invite scanned · Tap Connect to listen");
            scanFeedback.setVisibility(View.VISIBLE);
            receive.requestFocus();
        }
    }

    private void caption(Button button, String text) {
        if (!text.contentEquals(button.getText())) {
            button.setText(text);
            style(button, button.isSelected());
        }
    }

    private static void updateText(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }

    private void updateHealth(boolean listening, int live) {
        boolean visible = showStats && live != 0;
        healthPanel.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) return;
        updateText(networkInfo, ConnectionHealth.snapshot(this));
        captureInfo.setVisibility(listening ? View.GONE : View.VISIBLE);
        if (!listening) updateText(captureInfo, DirectAudioService.captureStats);
        for (int i = 0; i < healthSummary.length; i++) {
            DirectAudioService.Mix mix = DirectAudioService.mixes[i];
            boolean connected = listening && mix != null && (live & (1 << i)) != 0;
            Button summary = healthSummary[i];
            summary.setVisibility(connected ? View.VISIBLE : View.GONE);
            if (!connected || healthIds[i] != mix.id) counters[i].setVisibility(View.GONE);
            if (!connected) continue;
            healthIds[i] = mix.id;
            String name = mix.name;
            int separator = name.indexOf(" · ");
            if (separator > 0) name = name.substring(0, separator);
            if (name.isEmpty()) name = "Source " + (i + 1);
            else if (live == 3) name = (i + 1) + " · " + name;
            String state = DirectAudioService.paused ? "Paused" : mix.health;
            boolean expanded = counters[i].getVisibility() == View.VISIBLE;
            caption(summary, name + " · " + state + (expanded ? "  ▴" : "  ▾"));
            int color = state.startsWith("Steady") ? Palette.Action.START.ink(dark)
                    : state.startsWith("Interrupted") || state.startsWith("Uneven") ? (dark ? 0xffffce89 : 0xff794600) : ink;
            if (summary.getCurrentTextColor() != color) summary.setTextColor(color);
            if (expanded) {
                NowPlaying media = mix.info;
                String details = mix.counters.isEmpty() ? "Waiting for playback data…" : mix.counters;
                updateText(counters[i], details + (media == null ? "" : "\nMedia · " + media.diagnostic));
            }
        }
    }

    private final Runnable refresh = new Runnable() {
        public void run() {
            boolean active = DirectAudioService.active;
            networkButton.setVisibility(active ? View.GONE : View.VISIBLE);
            boolean listening = active && DirectAudioService.receiving;
            senderLevels.setVisibility(active && !listening && SenderMix.mode != SenderMix.MEDIA ? View.VISIBLE : View.GONE);
            mediaLevel.setVisibility(SenderMix.mode == SenderMix.BOTH ? View.VISIBLE : View.GONE);
            captureButton.setVisibility(selectedSource == SenderMix.MIC ? View.GONE : View.VISIBLE);
            int mask = DirectAudioService.occupied;
            int live = DirectAudioService.ready;
            boolean canAdd = active && live != 0 && mask != 3;
            if (adding && (!canAdd || !listening)) {
                adding = false;
                clearInvite();
            }
            String value = DirectAudioService.status;
            String invite = active ? DirectAudioService.invitation : "";
            if (!invite.equals(previous)) {
                previous = invite;
                boolean show = !invite.isEmpty();
                if (show) getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_SECURE);
                inviteZoom.close();
                image.setImageBitmap(show ? ScanActivity.renderCode(invite) : null);
                image.setVisibility(show ? View.VISIBLE : View.GONE);
                image.setKeepScreenOn(show);
            }
            if (!active && !warning.isEmpty()) value = warning;
            if (value.isEmpty()) value = "Use the same trusted Wi-Fi or VPN.";
            if (active && !invite.isEmpty())
                value = (invite.startsWith("cpy2/") ? "Pair only with your own receiver. " : "")
                        + "Scan with the camera beside the invite field, then tap Connect. Private code · 2 minutes.";
            else if (active && value.startsWith("Sending")) {
                long last = DirectAudioService.lastSignal;
                long age = (SystemClock.elapsedRealtime() - last) / 1000;
                value = (live == 3 ? "2 listeners · " : "1 listener · ") + (last == 0 ? "Connected · No audio detected yet" : age < 2
                        ? "Audio detected" : "Last audio detected " + age + " seconds ago")
                        + (tv ? "\nPress Home to play a video. Reopen this app to stop." : "");
            }
            if (listening && DirectAudioService.paused) value = "Paused · Play returns to live audio";
            updateHealth(listening, active ? live : 0);
            if (active && !DirectAudioService.notice.isEmpty()) value += "\n" + DirectAudioService.notice;
            if (!value.contentEquals(status.getText())) status.setText(value);
            if (pendingWireless != null && live != 0) pendingWireless = null;
            if (pendingWireless != null && !active && (value.startsWith("Wireless ADB failed")
                    || value.startsWith("ADB connected") || value.equals("Connection timed out."))) {
                String address = pendingWireless;
                pendingWireless = null;
                new AppDialog(DirectAudioActivity.this).setTitle("Could not start listening")
                        .setMessage(value).setPositiveButton("Review connection", (d,i) -> localAdb(address))
                        .setNegativeButton("Close", null).show();
            }
            boolean changed = (stop.getVisibility() == View.VISIBLE) != active;
            stop.setVisibility(active ? View.VISIBLE : View.GONE);
            caption(stop, listening ? (live == 3 ? "Stop both" : "Stop") : "Stop sharing");
            pause.setVisibility(listening ? View.VISIBLE : View.GONE);
            caption(pause, DirectAudioService.paused ? "Play" : "Pause");
            add.setVisibility(canAdd ? View.VISIBLE : View.GONE);
            mixer.setVisibility(listening && live != 0 ? View.VISIBLE : View.GONE);
            caption(add, listening ? (adding ? "Cancel adding source" : "Add second source") : "Add second listener");
            for (int i = 0; i < 2; i++) {
                boolean connected = (live & (1 << i)) != 0;
                sources[i].update(i, listening && connected ? DirectAudioService.mixes[i] : null);
                boolean adb = (DirectAudioService.adbSources & (1 << i)) != 0;
                boolean opus = (DirectAudioService.opusSources & (1 << i)) != 0;
                DirectAudioService.Mix entry = DirectAudioService.mixes[i];
                codec[i].setVisibility(listening && connected && adb && (entry == null || !entry.hasTicket) ? View.VISIBLE : View.GONE);
                caption(codec[i], (mask == 3 ? "Source " + (i + 1) : "Audio codec") + (opus ? " · Opus" : " · PCM"));
                disconnect[i].setVisibility(active && mask == 3 && (live == 3 || !connected)
                        ? View.VISIBLE : View.GONE);
                caption(disconnect[i], connected ? (listening ? "Stop source " : "Stop listener ") + (i+1)
                        : listening ? "Cancel connection" : "Cancel invite");
            }
            copy.setVisibility(invite.isEmpty() ? View.GONE : View.VISIBLE);
            if (!active) {
                savedControls(true);
                savedControls(false);
            }
            methods.setVisibility(active ? View.GONE : View.VISIBLE);
            share.setVisibility(active || adbMode ? View.GONE : View.VISIBLE);
            adbPanel.setVisibility(!active && adbMode ? View.VISIBLE : View.GONE);
            restart.setVisibility(active && live != 0 ? View.VISIBLE : View.GONE);
            connect.setVisibility(!active || adding ? View.VISIBLE : View.GONE);
            savedSender.setVisibility(active ? View.GONE : View.VISIBLE);
            caption(receive, adding ? "Listen to both" : "Connect");
            String hint = adding ? "Second one-time invite" : "Paste the sender’s invite";
            if (!hint.contentEquals(invitation.getHint())) invitation.setHint(hint);
            diagnostics.setVisibility(active && live != 0 ? View.VISIBLE : View.GONE);
            boolean remembered = (!active || adding) && SavedBridge.exists(DirectAudioActivity.this);
            synchronization.setVisibility(listening && live != 0 && !DirectAudioService.paused ? View.VISIBLE : View.GONE);
            codecs.setVisibility(listening && (live & DirectAudioService.adbSources) != 0
                    ? View.VISIBLE : View.GONE);
            peers.setVisibility(active && mask == 3 ? View.VISIBLE : View.GONE);
            forgetBridge.setVisibility(remembered && !active ? View.VISIBLE : View.GONE);
            bridgeSection.setVisibility(active && !adding ? View.GONE : View.VISIBLE);
            tabs.setVisibility(active ? View.GONE : View.VISIBLE);
            receiver.setVisibility((active ? listening : !sharing) ? View.VISIBLE : View.GONE);
            sender.setVisibility((active ? !invite.isEmpty() : sharing) ? View.VISIBLE : View.GONE);
            if (changed && tv) (active ? stop : sharing ? (adbMode ? adbTab : send) : listenTab).requestFocus();
            ui.postDelayed(this, 400);
        }
    };
    @Override protected void onResume() {
        super.onResume();
        if (getIntent().getBooleanExtra("showMicShare", false)) {
            getIntent().removeExtra("showMicShare");
            offerMicrophone();
        } else ListeningRecovery.resume(this);
        if (batteryStatus != null) batteryStatus.setText(ListeningRecovery.battery(this)
                + "\nIf playback stops in the background, choose Unrestricted under Battery.");
        refresh.run();
    }
    @Override protected void onPause() { ui.removeCallbacks(refresh); super.onPause(); }
    @Override protected void onStop() {
        // Release the QR bitmap when another TV app takes the foreground.
        previous = null;
        if (inviteZoom != null) inviteZoom.close();
        image.setImageDrawable(null);
        image.setVisibility(View.GONE);
        image.setKeepScreenOn(false);
        super.onStop();
    }
}
