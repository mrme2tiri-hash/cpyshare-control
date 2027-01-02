package local.tablet.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;

/** Tips follow the controls available in the current preview. */
final class PreviewGuide {
    private final SpannableStringBuilder text = new SpannableStringBuilder();

    private void section(String heading, String tips) {
        if (text.length() > 0) text.append("\n\n");
        text.append(heading, new StyleSpan(Typeface.BOLD), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.append("\n").append(tips);
    }

    static AlertDialog firstUse(Activity owner, DirectVideo stream) {
        VideoActivity viewer = stream == null ? null : (VideoActivity)owner;
        boolean viewOnly = stream != null && stream.viewOnly();
        String mode = viewer == null ? "bridge" : viewOnly ? "view" : "direct";
        return show(owner, mode, viewer != null, viewOnly, viewer != null && viewer.supportsPip(),
                viewer != null && viewer.supportsFloating());
    }

    static void reference(Activity owner) {
        show(owner, null, true, false, owner.getPackageManager().hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE), owner.getPackageName().endsWith(".alpha"));
    }

    static AlertDialog show(Activity owner, String mode, boolean direct, boolean viewOnly,
                            boolean pip, boolean floating) {
        SharedPreferences prefs = owner.getSharedPreferences("previewGuides", Activity.MODE_PRIVATE);
        if (owner.isFinishing() || owner.isDestroyed() || (mode != null && prefs.getBoolean(mode, false))) return null;
        PreviewGuide guide = new PreviewGuide();
        guide.section(viewOnly ? "View only" : "Control the remote device", viewOnly
                ? "This shared screen accepts no remote input. Tap Exit to close the preview."
                : "Tap, hold or swipe on the video. The triangle goes back, the circle goes Home and the square opens Recents. Exit closes the preview.");
        guide.section("Move the controls", viewOnly
                ? "Tap the up arrow to bring the toolbar back. Drag the arrow to move it."
                : "When the toolbar hides, tap the up arrow to show it again. Drag the arrow, Back or Home to move all three together.");
        if (direct && !viewOnly) guide.section("Fullscreen shortcuts",
                "Tap Rotate for a quarter turn. Hold it to restore the original orientation. Power toggles the remote screen. Unlock appears when locked. Tap Mixer for audio or the current video mode for quality settings.");
        if (pip) guide.section("Picture-in-picture",
                "Tap PiP to shrink the video or the headphones to open audio controls. You can also hold the top edge for 1½ seconds, then slide down.");
        if (floating) guide.section("Floating window",
                (pip ? "Hold PiP" : "Open the video mode menu and choose Floating window")
                + ". Drag the top dots to move and the bottom bar to resize. Tap minus to minimize, the bubble to reopen, the corners for fullscreen or × to stop."
                + (viewOnly ? "" : " Enable touch to interact with the video. Back and Home sit beside the resize bar."));
        if (mode == null) guide.section("Shared screens", "View-only invites hide remote input controls. PC previews have fewer shortcuts.");
        return new AppDialog(owner).setTitle("Preview controls and gestures").setMessage(guide.text)
                .setPositiveButton("Got it", (dialog, which) -> {
                    if (mode != null) prefs.edit().putBoolean(mode, true).apply();
                }).show();
    }
}
