package local.tablet.companion;

import android.content.Context;
import android.graphics.*;
import android.view.*;
import android.widget.*;

/** A bounded overlay. Only the video itself can forward remote touches. */
final class FloatingPreview {
    private final VideoActivity owner;
    private final FullPreview preview;
    private final WindowManager manager;
    private final WindowManager.LayoutParams params;
    private final FrameLayout frame;
    private final LinearLayout body;
    private final Button bubble, input;
    private final TextView message;
    private final Button resize;
    private final Runnable clearFeedback = () -> showFeedback("");
    private final float density;
    private boolean minimized, enabled, added;
    private int requestedWidth, videoWidth, videoHeight;

    FloatingPreview(VideoActivity activity, FullPreview controls, boolean viewOnly) {
        owner = activity;
        preview = controls;
        density = owner.getResources().getDisplayMetrics().density;
        Context context = owner.getApplicationContext();
        if (android.os.Build.VERSION.SDK_INT >= 30)
            context = owner.createDisplayContext(owner.getWindowManager().getDefaultDisplay())
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        manager = context.getSystemService(WindowManager.class);
        params = new WindowManager.LayoutParams(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        params.setTitle("cpyshare Alpha preview");
        frame = new FrameLayout(context);
        frame.setClipToOutline(true);
        frame.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        body = new LinearLayout(context);
        body.setOrientation(LinearLayout.VERTICAL);
        frame.addView(body, -1, -1);
        LinearLayout tools = new LinearLayout(context);
        body.addView(tools, -1, dp(48));
        Button grip = icon("Move window", 0);
        drag(grip, false);
        tools.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        Button minimize = icon("Minimize to bubble", 2);
        minimize.setOnClickListener(v -> minimize(true));
        tools.addView(minimize, slot());
        resize = icon("Drag to resize", 5);
        input = icon("Enable remote touch", 1);
        if (!viewOnly) {
            input.setOnClickListener(v -> {
                setInput(!enabled);
                showFeedback(enabled ? "Touch on" : "Touch off");
                resize.removeCallbacks(clearFeedback);
                resize.postDelayed(clearFeedback, 1400);
            });
            tools.addView(input, slot());
        } else tools.addView(new android.widget.Space(context), slot());
        tools.addView(grip, slot());
        Button expand = icon("Return to fullscreen", 3);
        expand.setOnClickListener(v -> owner.restoreViewer());
        tools.addView(expand, slot());
        Button close = icon("Stop video", 4);
        close.setOnClickListener(v -> preview.dismiss());
        tools.addView(close, slot());
        drag(resize, true);
        LinearLayout bottom = new LinearLayout(context);
        if (!viewOnly) bottom.addView(preview.navigationKey(owner, "Back"), dp(48), dp(48));
        bottom.addView(resize, slot());
        if (!viewOnly) bottom.addView(preview.navigationKey(owner, "Home"), dp(48), dp(48));
        body.addView(bottom, -1, dp(48));
        message = new TextView(context);
        message.setTextColor(Color.WHITE);
        message.setGravity(Gravity.CENTER);
        message.setVisibility(View.GONE);
        frame.addView(message, -1, -1);
        bubble = icon("Reopen preview", 6);
        bubble.setOnClickListener(v -> minimize(false));
        drag(bubble, false);
        frame.addView(bubble, -1, -1);
        bubble.setVisibility(View.GONE);
        frame.setBackground(VideoPicker.round(0xf51a293e, dp(17)));
        params.x = dp(14);
        params.y = dp(64);
        requestedWidth = dp(290);
    }

    private int dp(int value) { return Math.round(density * value); }
    private LinearLayout.LayoutParams slot() { return new LinearLayout.LayoutParams(0, -1, 1); }

    void open(int w, int h) {
        videoWidth = w;
        videoHeight = h;
        layout();
        manager.addView(frame, params);
        added = true;
    }

    void attach(TextureView video) {
        body.addView(video, 1, new LinearLayout.LayoutParams(-1, 0, 1));
    }

    void close() {
        if (!added) return;
        added = false;
        resize.removeCallbacks(clearFeedback);
        try { manager.removeViewImmediate(frame); }
        catch (IllegalArgumentException alreadyRemoved) { /* Overlay permission revoked. */ }
    }

    boolean acceptsTouch() { return enabled && !minimized && added; }

    private void showFeedback(String label) {
        resize.setText(label);
        resize.invalidate();
    }

    private void setInput(boolean on) {
        resize.removeCallbacks(clearFeedback);
        showFeedback("");
        if (!on) preview.cancelTouch();
        enabled = on;
        input.setSelected(on);
        input.setContentDescription(on ? "Disable remote touch" : "Enable remote touch");
        input.setTooltipText(input.getContentDescription());
        input.invalidate();
    }

    private void minimize(boolean small) {
        setInput(false);
        minimized = small;
        body.setVisibility(small ? View.INVISIBLE : View.VISIBLE);
        bubble.setVisibility(small ? View.VISIBLE : View.GONE);
        frame.setBackground(VideoPicker.round(small ? 0xff6945ac : 0xf51a293e, dp(small ? 28 : 17)));
        layout();
    }

    void reconnecting() {
        setInput(false);
        message.setText("Reconnecting…");
        message.setVisibility(View.VISIBLE);
    }

    void size(int w, int h) {
        message.setVisibility(View.GONE);
        if (videoWidth == w && videoHeight == h) return;
        videoWidth = w;
        videoHeight = h;
        layout();
    }

    void layout() {
        android.util.DisplayMetrics metrics = owner.getResources().getDisplayMetrics();
        int maxW = metrics.widthPixels, maxH = metrics.heightPixels - dp(72);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            WindowMetrics m = manager.getCurrentWindowMetrics();
            Insets safe = m.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            maxW = m.getBounds().width() - safe.left - safe.right;
            maxH = m.getBounds().height() - safe.top - safe.bottom;
        }
        int chrome = dp(48) + dp(48);
        int fit = Math.round((maxH - chrome) * (float)videoWidth / videoHeight);
        params.width = minimized ? dp(56) : Math.min(maxW, Math.max(dp(240), Math.min(fit, requestedWidth)));
        params.height = minimized ? dp(56) : Math.min(maxH, chrome + Math.round(params.width * (float)videoHeight / videoWidth));
        params.x = Math.max(0, Math.min(params.x, maxW - params.width));
        params.y = Math.max(0, Math.min(params.y, maxH - params.height));
        if (added) {
            try { manager.updateViewLayout(frame, params); }
            catch (RuntimeException lost) { frame.post(owner::restoreViewer); }
        }
    }

    private void drag(View handle, boolean resizing) {
        handle.setOnTouchListener(new View.OnTouchListener() {
            float downX, downY;
            int startX, startY, startWidth;
            boolean moved;
            final int slop = ViewConfiguration.get(owner).getScaledTouchSlop();

            @Override public boolean onTouch(View v, MotionEvent e) {
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        preview.cancelTouch();
                        downX = e.getRawX();
                        downY = e.getRawY();
                        startX = params.x;
                        startY = params.y;
                        startWidth = params.width;
                        moved = false;
                        break;
                    case MotionEvent.ACTION_MOVE:
                        int dx = Math.round(e.getRawX() - downX), dy = Math.round(e.getRawY() - downY);
                        if (!moved && Math.abs(dx) + Math.abs(dy) <= slop) break;
                        moved = true;
                        if (resizing) {
                            int delta = Math.abs(dx) > Math.abs(dy) ? dx : Math.round(dy * (float)videoWidth / videoHeight);
                            requestedWidth = Math.max(dp(240), startWidth + delta);
                        } else {
                            params.x = startX + dx;
                            params.y = startY + dy;
                        }
                        layout();
                        break;
                    case MotionEvent.ACTION_UP:
                        if (!moved) v.performClick();
                        break;
                }
                return true;
            }
        });
    }

    private Button icon(String label, int symbol) {
        Button b = new Button(owner) {
            final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c) {
                c.save();
                c.translate(getWidth()/2f, getHeight()/2f);
                c.scale(density, density);
                boolean active = isSelected();
                pen.setStyle(Paint.Style.FILL);
                pen.setColor(active ? 0xff9ccaff : 0x33ffffff);
                if (active || isPressed()) c.drawCircle(0,0,17,pen);
                pen.setColor(active ? 0xff10263d : symbol == 4 ? 0xffffacbb : 0xffdeedff);
                pen.setStrokeWidth(2);
                pen.setStrokeCap(Paint.Cap.ROUND);
                pen.setStyle(Paint.Style.STROKE);
                switch (symbol) {
                    case 0:
                        for (int x : new int[]{-3,3}) for (int y = -6; y <= 6; y += 6)
                            c.drawCircle(x,y,0.8f,pen);
                        break;
                    case 1:
                        c.drawCircle(-2,-2,8,pen);
                        c.drawCircle(-2,-2,3,pen);
                        c.drawLine(-2,-2,8,8,pen);
                        if (!active) c.drawLine(-10,9,9,-10,pen);
                        break;
                    case 2: c.drawLine(-7,0,7,0,pen); break;
                    case 3:
                        for (int i=0;i<4;i++) {
                            c.drawLine(-8,-8,-3,-8,pen);
                            c.drawLine(-8,-8,-8,-3,pen);
                            c.rotate(90);
                        }
                        break;
                    case 4:
                        c.drawLine(-6,-6,6,6,pen);
                        c.drawLine(-6,6,6,-6,pen);
                        break;
                    case 5:
                        if (length() == 0) {
                            pen.setStrokeWidth(4);
                            c.drawLine(-19,0,19,0,pen);
                        } else {
                            pen.setTextSize(14);
                            pen.setStyle(Paint.Style.FILL);
                            pen.setTextAlign(Paint.Align.CENTER);
                            c.drawText(getText().toString(), 0, 5, pen);
                        }
                        break;
                    case 6:
                        c.drawRoundRect(-12,-9,12,8,3,3,pen);
                        c.drawLine(-5,12,5,12,pen);
                        c.drawLine(0,8,0,12,pen);
                        break;
                }
                c.restore();
            }
        };
        b.setBackground(null);
        b.setStateListAnimator(null);
        b.setContentDescription(label);
        b.setTooltipText(label);
        return b;
    }
}
