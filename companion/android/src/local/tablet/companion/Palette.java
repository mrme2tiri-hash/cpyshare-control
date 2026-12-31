package local.tablet.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.widget.Switch;

/** Shared tonal surfaces for the two activities and their dialogs. */
final class Palette {
    final int page, card, fill, accent, onAccent, ink, muted;

    // Translucent action surfaces keep the underlying card visible.
    enum Action {
        START, STOP;

        int surface(boolean dark) {
            if (this == START) return dark ? 0x3839ce87 : 0x27139a59;
            return dark ? 0x38ff5c69 : 0x26df233c;
        }

        int ink(boolean dark) {
            if (this == START) return dark ? 0xff99f5c2 : 0xff00582e;
            return dark ? 0xffffb6bc : 0xff96152b;
        }
    }

    static Action action(CharSequence label, boolean dialogPrimary) {
        String text = label.toString();
        if (text.equals("Hide preview") || text.equals("Cancel preview") || text.equals("Stop") || text.startsWith("Stop ")) return Action.STOP;
        if (text.equals("Listen")) return dialogPrimary ? Action.START : null;
        if (text.equals("Show preview") || text.equals("View screen") || text.startsWith("Share with ") || text.startsWith("Listen to ") || text.equals("Connect")
                || text.equals("Start") || text.startsWith("Start ") || text.equals("Play"))
            return Action.START;
        return null;
    }

    static void styleBars(Activity activity, int page, boolean light) {
        activity.getWindow().setStatusBarColor(page);
        activity.getWindow().setNavigationBarColor(page);
        android.view.View decor = activity.getWindow().getDecorView();
        if (Build.VERSION.SDK_INT >= 30) {
            android.view.WindowInsetsController controller = decor.getWindowInsetsController();
            if (controller != null) {
                int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(light ? mask : 0, mask);
                return;
            }
        }
        decor.setSystemUiVisibility(light ?
                android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR : 0);
    }

    static boolean blue(Context c) {
        int mode = choice(c);
        return mode == 3 || mode == 4 || (mode == 0 && dark(c));
    }

    static boolean dynamic(Context c) {
        return Build.VERSION.SDK_INT >= 31 && !blue(c);
    }

    static int choice(Context c) {
        int value = c.getSharedPreferences("appearance", 0).getInt("theme", 0);
        // Preserve explicit choices made with the former palette switch.
        if ((value == 1 || value == 2) && !c.getSharedPreferences("appearance", 0).getBoolean("dynamic", true))
            return value == 2 ? 3 : 4;
        return value >= 1 && value <= 4 ? value : 0;
    }

    static boolean dark(Context c) {
        int mode = choice(c);
        return mode == 2 || mode == 3 || (mode == 0 && (c.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES);
    }

    private static String[] themes() {
        return new String[]{"Follow system", "Light", "AMOLED Dark", "cpyshare Blue", "cpyshare Blue Light"};
    }

    static String label(Context c) {
        return "Theme · " + themes()[choice(c)];
    }

    static AlertDialog choose(Activity activity, java.util.function.BooleanSupplier busy) {
        return new AppDialog(activity).setTitle("Appearance")
                .setSingleChoiceItems(themes(), choice(activity), (d, index) -> {
                    d.dismiss();
                    if (index == choice(activity) || busy.getAsBoolean()) return;
                    activity.getSharedPreferences("appearance", 0).edit().putInt("theme", index).remove("dynamic").apply();
                    activity.recreate();
                }).setNegativeButton("Cancel", null).show();
    }

    Palette(Context c, boolean dark) {
        boolean classic = blue(c);
        boolean system = dynamic(c);
        if (dark) {
            page = classic ? 0xff0e1621 : 0xff000000;
            card = classic ? 0xff192638 : 0xff121212;
            fill = classic ? 0xff2a3c53 : 0xff262626;
        } else {
            page = system ? c.getColor(android.R.color.system_neutral1_50) : 0xfff3f6fa;
            card = system ? c.getColor(android.R.color.system_neutral1_10) : 0xffffffff;
            fill = system ? c.getColor(android.R.color.system_accent2_100) : 0xffe6eef7;
        }
        if (dark && !classic) {
            accent = ink = muted = 0xffffffff;
            onAccent = 0xff000000;
        } else if (system) {
            accent = c.getColor(android.R.color.system_accent1_600);
            onAccent = 0xffffffff;
            ink = c.getColor(android.R.color.system_neutral1_900);
            muted = c.getColor(android.R.color.system_neutral2_700);
        } else {
            accent = dark ? 0xff9ecbff : 0xff135ea8;
            onAccent = dark ? 0xff102034 : 0xffffffff;
            ink = dark ? 0xfff0f5ff : 0xff142237;
            muted = dark ? 0xffb7c8df : 0xff52647a;
        }
    }

    private static GradientDrawable pill(int width, int height, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setSize(width, height);
        d.setCornerRadius(height / 2f);
        d.setColor(color);
        return d;
    }

    Switch toggle(Context c) {
        Switch view = new Switch(c);
        float density = c.getResources().getDisplayMetrics().density;
        int h = Math.round(32*density), w = Math.round(52*density);
        int[] on = {android.R.attr.state_checked};
        int[] off = {};
        StateListDrawable track = new StateListDrawable();
        // Keep the white AMOLED thumb distinct from both the track and the card.
        boolean amoled = page == 0xff000000;
        track.addState(on, pill(w,h,amoled ? 0xff666666 : accent));
        GradientDrawable outline = pill(w,h,fill);
        outline.setStroke(Math.round(2*density), muted);
        track.addState(off, outline);
        StateListDrawable thumb = new StateListDrawable();
        thumb.addState(on, new InsetDrawable(pill(h-h/4,h-h/4,amoled ? ink : onAccent), Math.round(4*density)));
        thumb.addState(off, new InsetDrawable(pill(h-h/4,h-h/4,muted), Math.round(4*density)));
        view.setTrackTintList(null);
        view.setThumbTintList(null);
        view.setShowText(false);
        view.setSplitTrack(false);
        view.setSwitchMinWidth(w);
        view.setSwitchPadding(Math.round(12*density));
        view.setTrackDrawable(track);
        view.setThumbDrawable(thumb);
        view.setTextSize(16);
        view.setMinHeight(Math.round(56*density));
        view.setTextColor(ink);
        return view;
    }
}
