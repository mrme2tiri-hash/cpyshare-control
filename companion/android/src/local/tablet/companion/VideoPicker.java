package local.tablet.companion;

import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.*;
import java.util.function.Consumer;

/** Shared mode selector for connection setup and the running viewer. */
final class VideoPicker extends LinearLayout {
    VideoMode mode;
    private final Palette colors;
    private final TextView detail;
    private final LinearLayout row;
    private final android.view.View pill;
    private final Consumer<VideoMode> changed;

    static GradientDrawable round(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(radius);
        return shape;
    }

    VideoPicker(Activity a, VideoMode initial, Consumer<VideoMode> changed) {
        super(a);
        this.changed = changed;
        colors = new Palette(a, Palette.dark(a));
        setOrientation(VERTICAL);
        int unit = Math.round(4 * getResources().getDisplayMetrics().density);
        FrameLayout track = new FrameLayout(a);
        track.setPadding(unit, unit, unit, unit);
        track.setBackground(round(colors.fill, 12 * unit));
        addView(track, -1, -2);
        pill = new android.view.View(a);
        pill.setBackground(round(colors.accent, 12 * unit));
        track.addView(pill, 0, -1);
        row = new LinearLayout(a);
        track.addView(row, -1, -2);
        for (VideoMode choice : VideoMode.values()) {
            Button button = new Button(a);
            button.setText(choice.label);
            button.setAllCaps(false);
            button.setMinWidth(0);
            button.setMinimumWidth(0);
            button.setSingleLine();
            button.setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            button.setPadding(unit, 0, unit, 0);
            button.setBackgroundTintList(null);
            button.setBackground(new android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(0x447f7f7f), null, round(0xffffffff, 12 * unit)));
            button.setStateListAnimator(null);
            button.setOnClickListener(v -> select(choice));
            row.addView(button, new LayoutParams(0, Math.round(48 * getResources().getDisplayMetrics().density), 1));
        }
        detail = new TextView(a);
        detail.setTextColor(colors.muted);
        detail.setTextSize(14);
        detail.setPadding(unit, 2 * unit, unit, unit);
        addView(detail);
        row.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> position(false));
        select(initial);
    }

    private void position(boolean animate) {
        android.view.View selected = row.getChildAt(mode.ordinal());
        if (selected.getWidth() == 0) return;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams)pill.getLayoutParams();
        if (lp.width != selected.getWidth()) {
            lp.gravity = Gravity.LEFT;
            lp.width = selected.getWidth();
            pill.setLayoutParams(lp);
        }
        pill.animate().cancel();
        if (animate && android.animation.ValueAnimator.areAnimatorsEnabled()) pill.animate().translationX(selected.getLeft()).setDuration(180).start();
        else pill.setTranslationX(selected.getLeft());
    }

    void select(VideoMode choice) {
        if (choice == mode) return;
        boolean notify = mode != null;
        mode = choice;
        for (int i = 0; i < row.getChildCount(); i++) {
            Button button = (Button)row.getChildAt(i);
            boolean selected = i == mode.ordinal();
            button.setSelected(selected);
            button.setTextColor(selected ? colors.onAccent : colors.ink);
        }
        detail.setText(mode.description);
        position(notify);
        if (notify && changed != null) changed.accept(choice);
    }
}
