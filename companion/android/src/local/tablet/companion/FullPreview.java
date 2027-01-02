package local.tablet.companion;

import android.view.KeyEvent;
import android.app.Activity;
import android.app.Dialog;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ArrayBlockingQueue;

/** One video surface and input queue, shared between fullscreen and floating mode. */
final class FullPreview extends Dialog {
    private final TextureView video;
    private final DirectVideo direct;
    private final ArrayBlockingQueue<String> events = new ArrayBlockingQueue<>(128);
    private volatile boolean closed, ready;
    private volatile Socket connection;
    private int width, height;
    private boolean touching;
    private VideoDock dock;
    private final PreviewBar bar;
    private final Runnable hide;
    private Runnable exit;
    private DirectKeys channel;
    private ManualKeys keypad;
    private android.app.AlertDialog warning;
    private boolean background;
    private android.app.AlertDialog guide;
    private boolean guidePending;
    private LinearLayout compact;
    private Button toolbarToggle;

    private void updateToggle() {
        if (toolbarToggle == null) return;
        boolean show = !background && bar.getVisibility() != View.VISIBLE;
        compact.setVisibility(show ? View.VISIBLE : View.GONE);
        toolbarToggle.setVisibility(compact.getVisibility());
    }

    Button navigationKey(Activity owner, String name) {
        Button b = nav(owner, name, new Palette(owner, true));
        b.setOnClickListener(v -> send(name));
        return b;
    }

    private Button quietNav(Activity owner, String name) {
        Button b = navigationKey(owner, name);
        b.setAlpha(.28f);
        return b;
    }

    private void addToggle(Activity owner, FrameLayout root) {
        int size = Math.round(48 * owner.getResources().getDisplayMetrics().density);
        int gap = Math.round(6 * owner.getResources().getDisplayMetrics().density);
        compact = new LinearLayout(owner);
        compact.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        boolean interactive = direct == null || !direct.viewOnly();
        toolbarToggle = new Button(owner) {
            private final android.graphics.Paint pen = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                float u = getWidth() / 48f;
                canvas.save();
                canvas.scale(u, u);
                pen.setStyle(android.graphics.Paint.Style.FILL);
                pen.setColor(isPressed() || isFocused() ? 0xff426182 : 0xe624354b);
                canvas.drawCircle(24, 24, 18, pen);
                pen.setColor(0xffe6f1ff);
                pen.setStrokeWidth(2.2f);
                pen.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                canvas.drawLine(18, 22, 24, 28, pen);
                canvas.drawLine(24, 28, 30, 22, pen);
                canvas.restore();
            }
        };
        toolbarToggle.setBackground(null);
        toolbarToggle.setStateListAnimator(null);
        toolbarToggle.setRotation(180f);
        toolbarToggle.setAlpha(.65f);
        toolbarToggle.setContentDescription("Show controls");
        toolbarToggle.setOnClickListener(v -> reveal());
        LinearLayout.LayoutParams slot = new LinearLayout.LayoutParams(size, size);
        slot.rightMargin = interactive ? gap : 0;
        compact.addView(toolbarToggle, slot);
        if (interactive) {
            LinearLayout.LayoutParams back = new LinearLayout.LayoutParams(size, size);
            back.rightMargin = gap;
            compact.addView(quietNav(owner, "Back"), back);
            compact.addView(quietNav(owner, "Home"), size, size);
        }
        compact.setMotionEventSplittingEnabled(false);
        CompactDrag drag = new CompactDrag(root, compact);
        for (int i = 0; i < compact.getChildCount(); i++)
            compact.getChildAt(i).setOnTouchListener(drag);
        root.addView(compact, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        updateToggle();
    }

    // Keep the group at the same relative position across rotation and window resizing.
    private static final class CompactDrag implements View.OnTouchListener {
        private final View root, group;
        private final int slop;
        private float x = .5f, y = 1f, downX, downY, startX, startY;
        private boolean moved;

        CompactDrag(View root, View group) {
            this.root = root;
            this.group = group;
            slop = android.view.ViewConfiguration.get(root.getContext()).getScaledTouchSlop();
            group.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> position());
            root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> position());
        }

        private void position() {
            group.setX(x * Math.max(0, root.getWidth() - group.getWidth()));
            group.setY(y * Math.max(0, root.getHeight() - group.getHeight()));
        }

        @Override public boolean onTouch(View button, MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                downX = event.getRawX();
                downY = event.getRawY();
                startX = group.getX();
                startY = group.getY();
                moved = false;
                button.setPressed(true);
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN) {
                moved = true;
                button.setPressed(false);
                return true;
            }
            float dx = event.getRawX() - downX, dy = event.getRawY() - downY;
            if (dx * dx + dy * dy > slop * slop) moved = true;
            if (moved && action == MotionEvent.ACTION_MOVE) {
                button.setPressed(false);
                int w = root.getWidth() - group.getWidth(), h = root.getHeight() - group.getHeight();
                if (w > 0) x = Math.max(0, Math.min(1, (startX + dx) / w));
                if (h > 0) y = Math.max(0, Math.min(1, (startY + dy) / h));
                position();
            }
            if (action == MotionEvent.ACTION_UP) {
                button.setPressed(false);
                if (!moved) button.performClick();
            }
            return true;
        }
    }

    private SurfaceTexture retained;
    private FrameLayout fullscreen;
    private FloatingPreview floating;

    boolean floating() { return floating != null; }

    void cancelTouch() {
        resetHold();
        if (touching) send("cancel");
        touching = false;
    }

    // Detaching retains the decoder's SurfaceTexture. Rebind it before the next
    // attach so the codec and ADB connection survive both window transitions.
    private void detachVideo() {
        android.view.ViewGroup parent = (android.view.ViewGroup)video.getParent();
        if (parent != null) parent.removeView(video);
        if (retained != null) {
            video.setSurfaceTexture(retained);
            retained = null;
        }
    }

    boolean floatVideo(VideoActivity owner) {
        if (floating != null || closed || !ready || width <= 0 || height <= 0) return false;
        background(true);
        try {
            floating = new FloatingPreview(owner, this, direct.viewOnly());
            floating.open(width, height);
            detachVideo();
            floating.attach(video);
            return true;
        } catch (RuntimeException error) {
            AppLog.event(owner, "Floating preview unavailable · " + error.getClass().getSimpleName());
            fullscreen();
            background(false);
            return false;
        }
    }

    void fullscreen() {
        if (floating == null) return;
        cancelTouch();
        if (video.getParent() != fullscreen) {
            detachVideo();
            fullscreen.addView(video, 0, new FrameLayout.LayoutParams(-1, -1));
        }
        floating.close();
        floating = null;
    }

    void displayChanged() {
        if (floating != null) floating.layout();
    }


    void background(boolean value) {
        background = value;
        if (value && guide != null) {
            guidePending = true;
            guide.dismiss();
        }
        updateToggle();
        if (value) {
            resetHold();
            if (touching) send("cancel");
            touching = false;
            controls = false;
            closeKeys();
            hide.run();
        } else reveal();
    }

    private void closeKeys() {
        if (warning != null) warning.dismiss();
        if (keypad != null) keypad.close();
        warning = null;
        keypad = null;
    }

    private void unlock(Activity owner) {
        if (background || closed || channel == null) return;
        closeKeys();
        if (direct.encrypted()) keypad = new ManualKeys(owner, channel);
        else warning = new AppDialog(owner).setTitle("Unencrypted ADB")
                .setMessage("Keys travel unencrypted. Continue only on a trusted private network.")
                .setNegativeButton("Cancel", null).setPositiveButton("Continue", (d, i) -> {
                    if (!closed && !background && channel != null) keypad = new ManualKeys(owner, channel);
                }).show();
    }

    static Button nav(Activity owner, String name, Palette c) {
        boolean icon = name.equals("Rotate 90°") || name.equals("Audio streaming")
                || name.equals("Home") || name.equals("Recents") || name.equals("Back")
                || name.equals("Power") || name.equals("PiP");
        Button button = icon ? new Button(owner) {
            @Override protected void onDraw(android.graphics.Canvas canvas) {
                super.onDraw(canvas);
                float unit = Math.min(getWidth(), getHeight()) / 48f;
                canvas.save();
                canvas.translate(getWidth()/2f, getHeight()/2f);
                canvas.scale(unit, unit);
                android.graphics.Paint pen = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                pen.setColor(c.ink);
                pen.setStyle(android.graphics.Paint.Style.STROKE);
                pen.setStrokeJoin(android.graphics.Paint.Join.ROUND);
                pen.setStrokeWidth(2);
                pen.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                if (name.equals("Audio streaming")) {
                    canvas.drawArc(-9,-9,9,9,180,180,false,pen);
                    canvas.drawRoundRect(-9,0,-4,9,2,2,pen);
                    canvas.drawRoundRect(4,0,9,9,2,2,pen);
                } else if (name.equals("Rotate 90°")) {
                    canvas.drawArc(-9,-9,9,9,0,280,false,pen);
                    canvas.drawLine(2,-9,-2,-12,pen);
                    canvas.drawLine(2,-9,-1,-5,pen);
                    canvas.rotate(32);
                    canvas.drawRoundRect(-3,-4.5f,3,4.5f,1,1,pen);
                } else if (name.equals("PiP")) {
                    canvas.drawRoundRect(-11,-8,11,8,2,2,pen);
                    pen.setStyle(android.graphics.Paint.Style.FILL);
                    canvas.drawRect(0,0,8,5,pen);
                } else if (name.equals("Home")) canvas.drawCircle(0,0,9,pen);
                else if (name.equals("Power")) {
                    pen.setStrokeCap(android.graphics.Paint.Cap.ROUND);
                    canvas.drawArc(-9,-8,9,10,-55,290,false,pen);
                    canvas.drawLine(0,-10,0,0,pen);
                }
                else if (name.equals("Recents")) canvas.drawRoundRect(-8,-8,8,8,3,3,pen);
                else {
                    if (getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) canvas.scale(-1,1);
                    android.graphics.Path path = new android.graphics.Path();
                    path.moveTo(-9,0); path.lineTo(7,-9); path.lineTo(7,9); path.close();
                    canvas.drawPath(path,pen);
                }
                canvas.restore();
            }
        } : new Button(owner);
        String description = name.equals("Power") ? "Press power button" : name.equals("PiP") ? "Picture-in-picture" : name;
        button.setContentDescription(description);
        button.setTooltipText(description);
        button.setAllCaps(false);
        button.setStateListAnimator(null);
        button.setPadding(0,0,0,0);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        if (!icon) {
            button.setText(name);
            button.setSingleLine();
            button.setAutoSizeTextTypeUniformWithConfiguration(11, 15, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
        }
        boolean highlight = name.equals("Unlock");
        button.setTextColor(highlight ? c.onAccent : c.ink);
        android.graphics.drawable.GradientDrawable pill = new android.graphics.drawable.GradientDrawable();
        pill.setCornerRadius(1000);
        pill.setColor(highlight ? c.accent : c.fill);
        button.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x447f7f7f), pill, null));
        return button;
    }

    FullPreview(Activity owner, MirrorPreview preview, int port, String pin, String token,
                String id, Runnable done, Runnable failed) {
        this(owner, preview, port, pin, token, id, done, failed, null);
    }

    FullPreview(Activity owner, DirectVideo stream, Runnable done) {
        this(owner, null, 0, null, null, null, done, null, stream);
    }

    private FullPreview(Activity owner, MirrorPreview preview, int port, String pin, String token,
                        String id, Runnable done, Runnable failed, DirectVideo stream) {
        super(owner, android.R.style.Theme_Black_NoTitleBar_Fullscreen);
        direct = stream;
        tv = stream != null && DirectAudioActivity.isTV(owner);
        FrameLayout root = new FrameLayout(owner);
        fullscreen = root;
        video = new TextureView(owner);
        video.setOpaque(false);
        video.setKeepScreenOn(true);
        root.addView(video, -1, -1);
        android.widget.TextView status = new android.widget.TextView(owner);
        if (direct != null) {
            status.setText("Connecting to device…");
            status.setGravity(Gravity.CENTER);
            root.addView(status, -1, -1);
        }
        bar = new PreviewBar(owner);
        bar.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
        hide = () -> {
            bar.setVisibility(View.GONE);
            updateToggle();
            if (dock != null) {
                dock.setVisibility(View.GONE);
                if (dock.expanded()) dock.expand(false);
            }
        };
        Palette colors = new Palette(owner, Palette.dark(owner));
        float density = owner.getResources().getDisplayMetrics().density;
        for (String name : new String[]{"Exit","PiP","Unlock","Power","Back","Home","Recents"}) {
            if (direct != null && direct.viewOnly() && !name.equals("PiP") && !name.equals("Exit")) continue;
            if (name.equals("PiP") && (direct == null || !((VideoActivity)owner).supportsPip())) continue;
            if (direct == null && name.equals("Power")) continue;
            Button button = nav(owner, name, colors);
            if (tv) AppDialog.navigation(button, Palette.dark(owner));
            if (name.equals("PiP") && ((VideoActivity)owner).supportsFloating()) {
                button.setTooltipText(null);
                button.setContentDescription("Picture-in-picture. Hold for floating window");
                button.setOnLongClickListener(v -> {
                    ((VideoActivity)owner).floatPreview();
                    return true;
                });
            }
            if (name.equals("Unlock")) {
                button.setVisibility(View.GONE);
                if (direct != null) direct.lockChanged = keys -> owner.runOnUiThread(() -> {
                    if (closed) return;
                    channel = keys;
                    button.setVisibility(keys == null ? View.GONE : View.VISIBLE);
                    if (keys == null) closeKeys();
                    reveal();
                });
            }
            button.setOnClickListener(v -> {
                if (name.equals("Exit")) dismiss();
                else if (name.equals("PiP")) ((VideoActivity)owner).enterPreview(true);
                else if (name.equals("Unlock")) unlock(owner);
                else { send(name); reveal(); }
            });
            bar.add(name, button);
        }
        LinearLayout tray = new LinearLayout(owner);
        tray.setOrientation(LinearLayout.VERTICAL);
        tray.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        root.addView(tray, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        tray.addView(bar, -1, -2);
        if (!tv) addToggle(owner, root);
        int pad = Math.round((tv ? 24 : 6) * density);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (compact != null) compact.setPadding(insets.getStableInsetLeft(), pad + insets.getStableInsetTop(),
                    insets.getStableInsetRight(), pad + insets.getStableInsetBottom());
            tray.setPadding(insets.getStableInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getStableInsetRight(), insets.getStableInsetBottom());
            return insets;
        });
        if (direct == null) {
            setContentView(root);
            getWindow().getDecorView().setSystemUiVisibility(5894);
        } else {
            exit = done;
            if (tv) {
                bar.setPadding(pad, pad, pad, pad);
                bar.setVisibility(View.GONE);
            }
            dock = new VideoDock(owner, direct, this::reveal);
            LinearLayout.LayoutParams placement = new LinearLayout.LayoutParams(-2, -2, 1);
            placement.setMargins(pad, 0, pad, 0);
            dock.setVisibility(bar.getVisibility());
            tray.addView(dock, 0, placement);
            owner.setContentView(root);
        }
        video.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> resize(width, height));
        video.setOnTouchListener((v,e) -> floating == null && direct != null && !tv && ((VideoActivity)owner).supportsPip()
                ? pipTouch((VideoActivity)owner, e) : touch(e));
        video.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture texture, int w, int h) {
                if (retained != null) {
                    video.setSurfaceTexture(retained);
                    retained = null;
                    return;
                }
                Surface surface = new Surface(texture);
                if (direct != null) {
                    direct.start(surface, events, new MirrorPreview.Listener() {
                        public void size(int x, int y) {
                            owner.runOnUiThread(() -> {
                                if (closed) return;
                                resize(x, y);
                                if (floating != null) floating.size(x, y);
                                ((VideoActivity)owner).aspect(x, y);
                                if (!ready && tv) Toast.makeText(owner,
                                        "Hold OK for controls · Hold Back to exit", Toast.LENGTH_LONG).show();
                                if (!ready && !tv) guidePending = true;
                                ready = true;
                                status.setVisibility(View.GONE);
                                reveal();
                            });
                        }
                        public void reconnecting() {
                            owner.runOnUiThread(() -> {
                                if (closed) return;
                                ready = touching = false;
                                if (floating != null) floating.reconnecting();
                                dock.updateRotation();
                                resetHold();
                                closeKeys();
                                status.setText("Network changed · Reconnecting…");
                                status.setVisibility(View.VISIBLE);
                            });
                        }
                        public void ended(String reason) {
                            owner.runOnUiThread(() -> {
                                if (closed) return;
                                dismiss();
                                Toast.makeText(owner, reason, Toast.LENGTH_LONG).show();
                            });
                        }
                    });
                    return;
                }
                if (!preview.expand(surface)) {
                    surface.release();
                    dismiss();
                    failed.run();
                    return;
                }
                guidePending = true;
                reveal();
                new Thread(() -> controls(port, pin, token, id), "fullscreen-input").start();
            }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                if (direct != null && !closed) { retained = texture; return false; }
                if (!closed) dismiss();
                return true;
            }
            public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {}
            public void onSurfaceTextureUpdated(SurfaceTexture t) {}
        });
        if (direct == null) setOnDismissListener(d -> done.run());
        restore = direct != null ? direct::close : () -> { if (!preview.expand(null)) failed.run(); };
    }

    private final Runnable restore;

    @Override public void dismiss() {
        if (!closed) {
            closed = true;
            if (guide != null) guide.dismiss();
            resetHold();
            bar.removeCallbacks(hide);
            events.clear();
            events.offer("end");
            closeKeys();
            restore.run();
            if (floating != null) { floating.close(); floating = null; }
            if (retained != null) retained.release();
            if (exit != null) exit.run();
            Socket socket = connection;
            if (socket != null) new Thread(() -> {
                try { socket.close(); } catch (Exception ignored) {}
            }, "touch-close").start();
        }
        if (direct == null) super.dismiss();
    }

    private final boolean tv;
    private boolean controls;

    boolean remote(KeyEvent e) {
        if (!tv || background || closed) return false;
        int code = e.getKeyCode();
        boolean up = e.getAction() == KeyEvent.ACTION_UP;
        boolean held = e.getEventTime() - e.getDownTime() >= android.view.ViewConfiguration.getLongPressTimeout();
        if (code == KeyEvent.KEYCODE_BACK) {
            if (up && !e.isCanceled()) {
                if (held) dismiss();
                else if (dock != null && dock.expanded()) dock.expand(false);
                else if (controls) {
                    controls = false;
                    hide.run();
                } else if (direct != null && direct.viewOnly()) dismiss();
                else send("Back");
            }
            return true;
        }
        String action;
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE: action = "PlayPause"; break;
            case KeyEvent.KEYCODE_MEDIA_PLAY: action = "Play"; break;
            case KeyEvent.KEYCODE_MEDIA_PAUSE: action = "Pause"; break;
            default:
                // The focused button handles arrows and OK while the toolbar is open.
                if (controls) return false;
                switch (code) {
                    case KeyEvent.KEYCODE_DPAD_CENTER:
                    case KeyEvent.KEYCODE_ENTER:
                        if (up && !e.isCanceled()) {
                            if (held) {
                                controls = true;
                                reveal();
                                bar.getChildAt(0).requestFocus();
                            } else send("Select");
                        }
                        return true;
                    case KeyEvent.KEYCODE_DPAD_LEFT: action = "Left"; break;
                    case KeyEvent.KEYCODE_DPAD_RIGHT: action = "Right"; break;
                    case KeyEvent.KEYCODE_DPAD_UP: action = "Up"; break;
                    case KeyEvent.KEYCODE_DPAD_DOWN: action = "Down"; break;
                    default: return false;
                }
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) send(action);
        return true;
    }

    private void reveal() {
        if (closed || background || (tv && !controls)) return;
        if (dock != null) {
            dock.updateRotation();
            dock.setVisibility(View.VISIBLE);
        }
        bar.setVisibility(View.VISIBLE);
        updateToggle();
        bar.removeCallbacks(hide);
        if (guidePending && guide == null) {
            guidePending = false;
            guide = PreviewGuide.firstUse((Activity)video.getContext(), direct);
            if (guide != null) guide.setOnDismissListener(dialog -> {
                guide = null;
                if (!background && !closed) reveal();
            });
        }
        if (guide == null && !tv && channel == null && (dock == null || !dock.expanded())) bar.postDelayed(hide, 3500);
    }

    static void fit(TextureView view, int width, int height) {
        float w = view.getWidth(), h = view.getHeight();
        if (w <= 0 || h <= 0 || width <= 0 || height <= 0) return;
        float scale = Math.min(w / width, h / height);
        Matrix matrix = new Matrix();
        matrix.setScale(width * scale / w, height * scale / h, w / 2, h / 2);
        view.setTransform(matrix);
    }

    void resize(int w, int h) {
        if (w != width || h != height) {
            resetHold();
            if (touching) send("cancel");
            touching = false;
        }
        width = w;
        height = h;
        fit(video, w, h);
    }

    private void send(String line) {
        if (direct != null && direct.viewOnly()) return;
        if (ready && !closed && !events.offer(line)) dismiss();
    }

    // Reserve only the upper strip so long presses elsewhere still reach Android.
    private MotionEvent pendingDown;
    private boolean armed, swallow;
    private final Runnable arm = this::armHold;

    private void armHold() {
        if (pendingDown == null || closed || background) return;
        armed = true;
        video.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
    }

    private void resetHold() {
        video.removeCallbacks(arm);
        if (pendingDown != null) pendingDown.recycle();
        pendingDown = null;
        armed = false;
    }

    private boolean pipTouch(VideoActivity owner, MotionEvent e) {
        int action = e.getActionMasked();
        float dp = owner.getResources().getDisplayMetrics().density;
        if (action == MotionEvent.ACTION_DOWN) {
            resetHold();
            swallow = false;
            if (!background && ready && e.getY() <= 56 * dp) {
                pendingDown = MotionEvent.obtain(e);
                video.postDelayed(arm, 1500);
                return true;
            }
        }
        if (swallow) return true;
        if (pendingDown == null) return touch(e);
        float dx = Math.abs(e.getX() - pendingDown.getX());
        float dy = e.getY() - pendingDown.getY();
        if (action == MotionEvent.ACTION_CANCEL) { resetHold(); return true; }
        if (armed) {
            boolean enter = dy >= 80 * dp && dy > dx && e.getPointerCount() == 1;
            if (enter || action != MotionEvent.ACTION_MOVE) {
                swallow = true;
                resetHold();
                if (enter) owner.enterPreview(true);
            }
            return true;
        }
        if (action == MotionEvent.ACTION_MOVE && Math.max(dx, Math.abs(dy)) <
                android.view.ViewConfiguration.get(owner).getScaledTouchSlop()) return true;
        touch(pendingDown);
        resetHold();
        return touch(e);
    }

    private boolean touch(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN && bar.getVisibility() == View.VISIBLE) reveal();
        if (!ready || closed || (direct != null && direct.viewOnly())) return true;
        if (floating != null ? !floating.acceptsTouch() : background) return true;
        StringBuilder data = new StringBuilder();
        float w = video.getWidth(), h = video.getHeight();
        float scale = Math.min(w / width, h / height);
        int n = e.getPointerCount();
        if (n > 5 || action == MotionEvent.ACTION_CANCEL) {
            if (touching) send("cancel");
            touching = false;
            return true;
        }
        for (int i = 0; i < n; i++) {
            float x = (e.getX(i) - w / 2) / (scale * width) + .5f;
            float y = (e.getY(i) - h / 2) / (scale * height) + .5f;
            if (x < 0 || x > 1 || y < 0 || y > 1) {
                if (touching) send("cancel");
                touching = false;
                return true;
            }
            data.append(" ").append(e.getPointerId(i)).append(" ").append(Math.round(x*10000))
                .append(" ").append(Math.round(y*10000));
        }
        if (action == MotionEvent.ACTION_DOWN) touching = true;
        if (touching) send(e.getAction() + " " + width + " " + height + data);
        if (action == MotionEvent.ACTION_UP) touching = false;
        return true;
    }

    private void controls(int port, String pin, String token, String id) {
        try (Socket socket = Link.socket(pin)) {
            connection = socket;
            if (closed || !Link.send(socket, port, token + " target." + id + ".touch").optBoolean("ready")) return;
            socket.setTcpNoDelay(true);
            ready = true;
            AppLog.event(getContext(), "Fullscreen touch connected");
            while (!closed) {
                String line = events.take();
                if (closed) break;
                socket.getOutputStream().write((line + "\n").getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
            }
        } catch (Exception error) {
            if (!closed) AppLog.event(getContext(), "Fullscreen touch failure " + error.getClass().getSimpleName());
            // No replay or automatic reconnection after a transport change.
        } finally {
            ready = false;
            if (!closed) video.post(() -> {
                if (!closed) Toast.makeText(getContext(), "Touch unavailable. Check the device and PC helper.", Toast.LENGTH_LONG).show();
            });
        }
    }
}
