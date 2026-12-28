package local.tablet.companion;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.widget.Switch;

/** Shared tonal surfaces for the two activities and their dialogs. */
final class Palette {
    final int page, card, fill, accent, onAccent, ink, muted;

    static boolean blue(Context c) {
        return !c.getSharedPreferences("appearance", 0).getBoolean("dynamic", true);
    }

    static boolean dynamic(Context c) {
        return Build.VERSION.SDK_INT >= 31 && !blue(c);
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
        if (system) {
            accent = c.getColor(dark ? android.R.color.system_accent1_200 : android.R.color.system_accent1_600);
            onAccent = dark ? c.getColor(android.R.color.system_accent1_800) : 0xffffffff;
            ink = c.getColor(dark ? android.R.color.system_neutral1_50 : android.R.color.system_neutral1_900);
            muted = c.getColor(dark ? android.R.color.system_neutral2_200 : android.R.color.system_neutral2_700);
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
        track.addState(on, pill(w,h,accent));
        GradientDrawable outline = pill(w,h,fill);
        outline.setStroke(Math.round(2*density), muted);
        track.addState(off, outline);
        StateListDrawable thumb = new StateListDrawable();
        thumb.addState(on, new InsetDrawable(pill(h-h/4,h-h/4,onAccent), Math.round(4*density)));
        thumb.addState(off, new InsetDrawable(pill(h/2,h/2,muted), Math.round(8*density)));
        // Both states use the same outer thumb size.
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
