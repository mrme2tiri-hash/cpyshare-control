package local.tablet.companion;

import android.app.Activity;
import android.app.Dialog;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;

/** Brightness belongs to the temporary window, never to the user's system settings. */
final class QrZoom {
    private Dialog overlay;

    QrZoom(Activity activity, ImageView code) {
        code.setFocusable(true);
        code.setContentDescription("Enlarge QR code and increase brightness");
        code.setOnClickListener(v -> {
            if (overlay != null || code.getDrawable() == null || activity.isFinishing()) return;
            Dialog dialog = new Dialog(activity, android.R.style.Theme_Material_NoActionBar_Fullscreen);
            ImageView large = new ImageView(activity);
            large.setImageDrawable(code.getDrawable().getConstantState().newDrawable());
            large.setBackgroundColor(android.graphics.Color.BLACK);
            large.setScaleType(ImageView.ScaleType.FIT_CENTER);
            large.setContentDescription("Close enlarged QR code");
            large.setFocusable(true);
            large.setOnClickListener(view -> dialog.dismiss());
            dialog.setContentView(large);
            android.view.Window window = dialog.getWindow();
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            WindowManager.LayoutParams params = window.getAttributes();
            params.screenBrightness = 1;
            window.setAttributes(params);
            dialog.setOnDismissListener(d -> overlay = null);
            overlay = dialog;
            dialog.show();
            large.requestFocus();
        });
        code.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            public void onViewAttachedToWindow(View view) {}
            public void onViewDetachedFromWindow(View view) { close(); }
        });
    }

    void close() {
        if (overlay != null) overlay.dismiss();
        overlay = null;
    }
}
