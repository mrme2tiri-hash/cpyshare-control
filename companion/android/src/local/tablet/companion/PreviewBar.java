package local.tablet.companion;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;

/** Keep the main navigation together. Only device actions move to the upper row. */
final class PreviewBar extends LinearLayout {
    private final int gap, target;
    private int upper, lower;
    private boolean split, locked;
    private View power, unlock;

    PreviewBar(Context context) {
        super(context);
        float density = getResources().getDisplayMetrics().density;
        gap = Math.round(6 * density);
        target = Math.round(48 * density);
        setPadding(gap, gap, gap, gap);
    }

    void add(String action, View button) {
        if (action.equals("Power")) power = button;
        if (action.equals("Unlock")) unlock = button;
        addView(button);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int count = 0;
        for (int i = 0; i < getChildCount(); i++)
            if (getChildAt(i).getVisibility() != GONE) count++;
        locked = unlock != null && unlock.getVisibility() != GONE;
        int available = width - getPaddingLeft() - getPaddingRight();
        split = (power != null || locked) && available < count * (target + gap) - gap + (locked ? target : 0);
        upper = split ? (power == null ? 0 : 1) + (locked ? 1 : 0) : 0;
        lower = count - upper;
        int height = getPaddingTop() + getPaddingBottom() + target + (split ? target + gap : 0);
        setMeasuredDimension(width, resolveSize(height, heightSpec));
        arrange(false);
    }

    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        arrange(true);
    }

    private void arrange(boolean layout) {
        int available = getMeasuredWidth() - getPaddingLeft() - getPaddingRight();
        // Reserve an extra target for the Unlock label whenever it shares a row with icons.
        int extra = locked && !split ? target : 0;
        int high = 0, low = 0, offset = 0;
        for (int i = 0; i < getChildCount(); i++) {
            View v = getChildAt(i);
            if (v.getVisibility() == GONE) continue;
            boolean above = split && (v == power || v == unlock);
            int count = above ? upper : lower;
            int column = above ? high++ : low++;
            int rowWidth = above ? Math.min(available, count * target * 2 + gap) : available;
            int start = getPaddingLeft() + (available - rowWidth) / 2;
            int stride = rowWidth + gap - extra;
            int left = start + column * stride / count + offset;
            if (v == unlock) offset = extra;
            int right = start + (column + 1) * stride / count - gap + offset;
            int top = getPaddingTop() + (split && !above ? target + gap : 0);
            if (layout) v.layout(left, top, right, top + target);
            else v.measure(MeasureSpec.makeMeasureSpec(Math.max(0, right - left), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(target, MeasureSpec.EXACTLY));
        }
    }
}
