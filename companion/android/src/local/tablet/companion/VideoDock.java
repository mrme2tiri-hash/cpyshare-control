package local.tablet.companion;

import android.app.Activity;
import android.view.Gravity;
import android.widget.*;

final class VideoDock extends LinearLayout {
    private final DirectVideo stream;
    private final Button toggle;
    private final TextView stats;
    private final ScrollView panel;
    private final Runnable visibility;
    private final float scale;
    private final Runnable refresh = new Runnable() {
        public void run() {
            if (!expanded() || !isShown()) return;
            stats.setText(stream.statistics());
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
        TextView title = new TextView(owner);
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
        body.addView(new VideoPicker(owner, stream.mode(), mode -> {
            stream.select(mode);
            label();
        }));
        stats = new TextView(owner);
        stats.setTextSize(13);
        stats.setTextColor(c.ink);
        stats.setPadding(dp(4), dp(6), 0, 0);
        body.addView(stats);
        LayoutParams lp = new LayoutParams(-1, -2, 1);
        lp.bottomMargin = dp(6);
        addView(panel, lp);
        toggle = FullPreview.nav(owner, "Video mode", c);
        toggle.setOnClickListener(v -> expand(!expanded()));
        addView(toggle, dp(124), dp(48));
        panel.setVisibility(GONE);
        label();
    }

    private int dp(int n) { return Math.round(n * scale); }

    @Override protected void onMeasure(int width, int height) {
        int w = Math.min(dp(392), MeasureSpec.getSize(width));
        int h = Math.min(dp(290), MeasureSpec.getSize(height));
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.AT_MOST));
    }

    boolean expanded() { return panel.getVisibility() == VISIBLE; }

    private void label() {
        toggle.setText(stream.mode().label + (expanded() ? "  ▾" : "  ▴"));
        toggle.setContentDescription("Video mode, " + stream.mode().label);
    }

    void expand(boolean open) {
        panel.setVisibility(open ? VISIBLE : GONE);
        label();
        removeCallbacks(refresh);
        if (open) {
            panel.scrollTo(0, 0);
            refresh.run();
        }
        visibility.run();
    }

    @Override protected void onDetachedFromWindow() {
        removeCallbacks(refresh);
        super.onDetachedFromWindow();
    }
}
