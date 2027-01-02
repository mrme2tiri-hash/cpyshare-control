package local.tablet.companion;

import android.app.*;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.*;
import android.view.*;
import android.widget.*;

/** Keep native dialog semantics, including secure windows and list navigation. */
final class AppDialog extends AlertDialog.Builder {
    static final Object PRIMARY = new Object();
    private final Activity owner;
    private final boolean dark;
    private final Palette colors;
    private final int ink, accent, fill;

    AppDialog(Activity activity) {
        super(activity);
        owner = activity;
        android.util.TypedValue value = new android.util.TypedValue();
        activity.getTheme().resolveAttribute(android.R.attr.isLightTheme, value, true);
        dark = value.data == 0;
        colors = new Palette(activity, dark);
        ink = colors.ink;
        accent = colors.accent;
        fill = colors.fill;
    }

    private static int dp(View v, int n) {
        return Math.round(v.getResources().getDisplayMetrics().density * n);
    }

    private static GradientDrawable surface(View v, int color, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setCornerRadius(dp(v, radius));
        d.setColor(color);
        return d;
    }

    static void navigation(View root, boolean dark) {
        if (root instanceof ViewGroup && !(root instanceof ListView)) {
            ViewGroup group = (ViewGroup)root;
            for (int i = 0; i < group.getChildCount(); i++) navigation(group.getChildAt(i), dark);
            return;
        }
        if (!(root instanceof Button || root instanceof EditText || root instanceof ImageButton
                || root instanceof SeekBar || root instanceof ListView)) return;
        GradientDrawable ring = surface(root, Color.TRANSPARENT, 12);
        ring.setStroke(dp(root, 3), dark ? Color.WHITE : 0xff091d35);
        GradientDrawable edge = surface(root, Color.TRANSPARENT, 12);
        edge.setStroke(dp(root, 5), dark ? (Palette.blue(root.getContext()) ? 0xff091d35 : Color.BLACK) : Color.WHITE);
        LayerDrawable outline = new LayerDrawable(new Drawable[]{edge, ring});
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_enabled, android.R.attr.state_focused}, outline);
        if (root instanceof ListView) {
            GradientDrawable selection = surface(root, dark ? (Palette.blue(root.getContext()) ? 0xff365579 : 0xff444444) : 0xffc7e1ff, 10);
            selection.setStroke(dp(root, 3), dark ? Color.WHITE : 0xff091d35);
            ((ListView)root).setSelector(selection);
        } else {
            root.setDefaultFocusHighlightEnabled(false);
            root.setForeground(states);
            root.setStateListAnimator(null);
        }
    }

    private void rows(ListView list) {
        list.setDivider(null);
        list.setDividerHeight(dp(list, 6));
        list.setPadding(dp(list, 18), dp(list, 8), dp(list, 18), dp(list, 8));
    }

    @Override public AlertDialog.Builder setItems(CharSequence[] items, android.content.DialogInterface.OnClickListener click) {
        return setAdapter(choices(items, false), click);
    }

    @Override public AlertDialog.Builder setSingleChoiceItems(CharSequence[] items, int checked,
            android.content.DialogInterface.OnClickListener click) {
        return setSingleChoiceItems(choices(items, true), checked, click);
    }

    private ListAdapter choices(CharSequence[] items, boolean radio) {
        return new ArrayAdapter<CharSequence>(getContext(), radio ? android.R.layout.simple_list_item_single_choice
                : android.R.layout.simple_list_item_1, items) {
            @Override public View getView(int position, View recycled, ViewGroup parent) {
                TextView text = (TextView)super.getView(position, recycled, parent);
                View row = text;
                text.setSingleLine(false);
                text.setMinHeight(dp(row, 50));
                text.setPadding(dp(row, 14), dp(row, 10), dp(row, 14), dp(row, 10));
                text.setTextColor(ink);
                StateListDrawable bg = new StateListDrawable();
                GradientDrawable highlight = surface(row, accent == Color.WHITE ? 0xff444444 : dark ? 0xff365579 : 0xffc7e1ff, 12);
                highlight.setStroke(dp(row, 2), accent);
                bg.addState(new int[]{android.R.attr.state_selected}, highlight);
                bg.addState(new int[]{android.R.attr.state_pressed}, highlight);
                bg.addState(new int[]{}, surface(row, fill, 12));
                row.setBackground(bg);
                row.setLayoutParams(new AbsListView.LayoutParams(-1, -2));
                return row;
            }
        };
    }

    @Override public AlertDialog create() {
        AlertDialog dialog = super.create();
        View previous = owner.getCurrentFocus();
        dialog.setOnShowListener(ignored -> {
            Window window = dialog.getWindow();
            View decor = window.getDecorView();
            window.setBackgroundDrawable(new InsetDrawable(
                    surface(decor, colors.card, 28), dp(decor, 12)));
            window.setDimAmount(.58f);
            style(decor);
            if (dialog.getListView() != null) rows(dialog.getListView());
            if (DirectAudioActivity.isTV(owner)) navigation(decor, dark);
            int width = Math.min(dp(decor, 584), owner.getWindow().getDecorView().getWidth());
            if (width > 0) window.setLayout(width, window.getAttributes().height);
        });
        dialog.setOnDismissListener(ignored -> {
            if (previous != null && previous.isShown() && previous.isEnabled()
                    && !previous.isInTouchMode() && !owner.isFinishing()) previous.requestFocus();
        });
        return dialog;
    }

    private void style(View view) {
        if (view.getTag() == Help.class || view instanceof ListView || view instanceof VideoPicker) return; // Owns its selection styling.
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup)view;
            for (int i = 0; i < group.getChildCount(); i++) style(group.getChildAt(i));
            return;
        }
        if (!(view instanceof TextView)) return;
        TextView text = (TextView)view;
        text.setTextColor(ink);
        if (view instanceof CompoundButton) {
            ((CompoundButton)view).setButtonTintList(ColorStateList.valueOf(accent));
            text.setMinHeight(dp(view, 48));
        } else if (view instanceof Button || view instanceof EditText) {
            boolean primary = view.getId() == android.R.id.button1 || view.getTag() == PRIMARY;
            boolean secondary = view.getId() == android.R.id.button2 || view.getId() == android.R.id.button3;
            Palette.Action action = view instanceof Button ? Palette.action(text.getText(), primary) : null;
            int color = action != null ? action.ink(dark) : primary ? colors.onAccent : secondary ? accent : ink;
            if (view instanceof Button) text.setAllCaps(false);
            text.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                    new int[]{(color & 0xffffff) | 0x77000000, color}));
            text.setHintTextColor(colors.muted);
            text.setMinHeight(dp(view, 48));
            text.setStateListAnimator(null);
            text.setBackgroundTintList(null);
            text.setBackground(new RippleDrawable(ColorStateList.valueOf(accent == Color.WHITE ? 0x33ffffff : 0x3386beff),
                    surface(view, action != null ? action.surface(dark) : primary ? accent : secondary ? Color.TRANSPARENT : fill, view instanceof Button ? 24 : 12), null));
            text.setPadding(dp(view, 12), dp(view, 8), dp(view, 12), dp(view, 8));
            if (view.getId() != android.R.id.button1 && !secondary && view.getLayoutParams() instanceof LinearLayout.LayoutParams) {
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams)view.getLayoutParams();
                lp.topMargin = dp(view, 6);
                view.setLayoutParams(lp);
            }
        }
    }
}
