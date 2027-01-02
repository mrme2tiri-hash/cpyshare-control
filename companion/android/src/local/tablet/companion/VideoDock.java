package local.tablet.companion;

import android.app.Activity;
import android.view.Gravity;
import android.widget.*;

final class VideoDock extends LinearLayout {
    private final DirectVideo stream;
    private final Button toggle;
    private Button turn, restore;
    private final TextView stats;
    private final RemoteMixer levels;
    private final LinearLayout settings;
    private final TextView title;
    private final Button mixer;
    private final ScrollView panel;
    private final Runnable visibility;
    private final float scale;
    private final Runnable refresh = new Runnable() {
        public void run() {
            if (!expanded() || !isShown()) return;
            stats.setText(stream.statistics());
            updateRotation();
            postDelayed(this, 1000);
        }
    };

    VideoDock(Activity owner, DirectVideo stream, Runnable visibility) {
        super(owner);
        this.stream = stream;
        this.visibility = visibility;
        scale = getResources().getDisplayMetrics().density;
        Palette c = new Palette(owner, Palette.dark(owner));
        setOrientation(VERTICAL);
        setGravity(Gravity.END);
        panel = new ScrollView(owner);
        panel.setBackground(VideoPicker.round((c.card & 0xffffff) | 0xf5000000, dp(26)));
        panel.setElevation(dp(6));
        LinearLayout body = new LinearLayout(owner);
        body.setPadding(dp(14), dp(4), dp(14), dp(12));
        body.setOrientation(VERTICAL);
        panel.addView(body);
        LinearLayout header = new LinearLayout(owner);
        header.setGravity(Gravity.CENTER_VERTICAL);
        title = new TextView(owner);
        title.setText("Video mode");
        title.setTextColor(c.ink);
        title.setTextSize(17);
        header.addView(title, new LayoutParams(0, -2, 1));
        Help.question(owner, header, "videomode", c.accent);
        Button close = FullPreview.nav(owner, "×", c);
        close.setContentDescription("Close video settings");
        close.setOnClickListener(v -> expand(false));
        header.addView(close, dp(48), dp(48));
        body.addView(header);
        levels = new RemoteMixer(owner, stream, c);
        body.addView(levels);
        settings = new LinearLayout(owner);
        settings.setOrientation(VERTICAL);
        body.addView(settings);
        settings.addView(new VideoPicker(owner, stream.mode(), mode -> {
            stream.select(mode);
            label();
        }));
        stats = new TextView(owner);
        stats.setTextSize(13);
        stats.setTextColor(c.ink);
        stats.setPadding(dp(4), dp(6), 0, 0);

        if (((VideoActivity)owner).supportsFloating()) {
            Button floating = FullPreview.nav(owner, "Floating window", c);
            floating.setOnClickListener(v -> {
                expand(false);
                ((VideoActivity)owner).floatPreview();
            });
            LinearLayout windowRow = new LinearLayout(owner);
            windowRow.addView(floating, new LayoutParams(0, dp(48), 1));
            Help.question(owner, windowRow, "floating", c.accent);
            LayoutParams windowSize = new LayoutParams(-1, -2);
            windowSize.bottomMargin = dp(6);
            settings.addView(windowRow, windowSize);
        }
        if (!stream.viewOnly()) {
            LinearLayout actions = new LinearLayout(owner);
            actions.setGravity(Gravity.CENTER_VERTICAL);
            turn = FullPreview.nav(owner, "Rotate 90°", c);
            turn.setContentDescription("Rotate remote device 90 degrees. Hold to restore rotation");
            restore = FullPreview.nav(owner, "Restore", c);
            restore.setContentDescription("Restore original remote rotation");
            turn.setOnLongClickListener(v -> {
                visibility.run();
                if (restore.isEnabled()) rotate(true);
                else Toast.makeText(owner, "Already at original rotation", Toast.LENGTH_SHORT).show();
                return true;
            });
            turn.setOnClickListener(v -> {
                visibility.run();
                rotate(false);
            });
            restore.setOnClickListener(v -> rotate(true));
            restore.setText("Restore rotation");
            LayoutParams size = new LayoutParams(0, dp(48), 1);

            actions.addView(restore, size);
            Help.question(owner, actions, "rotation", c.accent);
            settings.addView(actions);
            updateRotation();
        }
        settings.addView(stats);
        LayoutParams lp = new LayoutParams(-1, -2, 1);
        lp.bottomMargin = dp(6);
        addView(panel, lp);
        toggle = FullPreview.nav(owner, "Video mode", c);
        LinearLayout row = new LinearLayout(owner);
        row.setLayoutDirection(LAYOUT_DIRECTION_LTR);
        mixer = FullPreview.nav(owner, "Mixer", c);
        mixer.setOnClickListener(v -> showPanel(true));
        row.addView(mixer, new LayoutParams(0, -1, 1));
        VideoActivity viewer = (VideoActivity)owner;
        if (viewer.supportsPip()) {
            Button audio = FullPreview.nav(owner, "Audio streaming", c);
            audio.setContentDescription("Open audio streaming with video in picture-in-picture");
            audio.setOnClickListener(v -> viewer.enterPreview(true, true));
            LayoutParams audioSize = new LayoutParams(dp(48), -1);
            audioSize.setMargins(dp(6), 0, 0, 0);
            row.addView(audio, audioSize);
        }
        if (turn != null) {
            LayoutParams rotateSize = new LayoutParams(dp(48), -1);
            rotateSize.leftMargin = dp(6);
            row.addView(turn, rotateSize);
        }
        toggle.setOnClickListener(v -> showPanel(false));
        LayoutParams modeSize = new LayoutParams(0, -1, 1.25f);
        modeSize.leftMargin = dp(6);
        row.addView(toggle, modeSize);
        addView(row, -1, dp(48));
        panel.setVisibility(GONE);
        label();
    }

    void updateRotation() {
        if (turn == null) return;
        RemoteRotation session = stream.rotation;
        boolean ready = session != null && !session.busy();
        turn.setEnabled(ready);
        turn.setAlpha(ready ? 1f : .45f);
        restore.setEnabled(ready && session.changed);
        restore.setAlpha(restore.isEnabled() ? 1f : .45f);
    }

    private void rotate(boolean reset) {
        RemoteRotation session = stream.rotation;
        if (session == null || stream.viewOnly()) return;
        session.request(reset, ok -> post(() -> {
            updateRotation();
            if (ok && !reset && session == stream.rotation && turn.isShown()
                    && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                turn.animate().cancel();
                turn.setRotation(-90f);
                turn.animate().rotation(0f).setDuration(220)
                        .setInterpolator(new android.view.animation.DecelerateInterpolator()).start();
            }
            if (!ok && session == stream.rotation && isAttachedToWindow())
                Toast.makeText(getContext(), "The device could not confirm rotation.", Toast.LENGTH_SHORT).show();
        }));
        updateRotation();
    }

    private int dp(int n) { return Math.round(n * scale); }

    @Override protected void onMeasure(int width, int height) {
        int w = Math.min(dp(392), MeasureSpec.getSize(width));
        int h = Math.min(dp(380), MeasureSpec.getSize(height));
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST));
    }

    boolean expanded() { return panel.getVisibility() == VISIBLE; }

    private void showPanel(boolean audio) {
        boolean open = !expanded() || (levels.getVisibility() == VISIBLE) != audio;
        levels.setVisibility(audio ? VISIBLE : GONE);
        settings.setVisibility(audio ? GONE : VISIBLE);
        title.setText(audio ? "Remote mixer" : "Video mode");
        if (open && audio) levels.showLevels();
        expand(open);
    }

    private void label() {
        boolean mixing = expanded() && levels.getVisibility() == VISIBLE;
        mixer.setText(mixing ? "Mixer  ▾" : "Mixer  ▴");
        toggle.setText(stream.mode().label + (expanded() && !mixing ? "  ▾" : "  ▴"));
        toggle.setContentDescription("Video mode, " + stream.mode().label);
    }

    void expand(boolean open) {
        panel.setVisibility(open ? VISIBLE : GONE);
        label();
        removeCallbacks(refresh);
        if (open) {
            panel.scrollTo(0, 0);
            if (settings.getVisibility() == VISIBLE) refresh.run();
        }
        visibility.run();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(refresh);
        super.onDetachedFromWindow();
    }
}
