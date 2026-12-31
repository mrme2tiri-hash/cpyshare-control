package local.tablet.companion;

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

/** Only the fullscreen surface has a remote input listener. */
final class FullPreview extends Dialog {
    private final TextureView video;
    private final DirectVideo direct;
    private final ArrayBlockingQueue<String> events = new ArrayBlockingQueue<>(64);
    private volatile boolean closed, ready;
    private volatile Socket connection;
    private int width, height;
    private boolean touching;
    private final LinearLayout bar;
    private final Runnable hide;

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
        FrameLayout root = new FrameLayout(owner);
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
        bar = new LinearLayout(owner);
        hide = () -> bar.setVisibility(View.GONE);
        String[] names = {"Back", "Home", "Recents", "Exit"};
        for (String name : names) {
            Button button = new Button(owner);
            button.setText(name);
            button.setAllCaps(false);
            button.setOnClickListener(v -> {
                if (name.equals("Exit")) dismiss();
                else { send(name); reveal(); }
            });
            bar.addView(button, new LinearLayout.LayoutParams(0, -2, 1));
        }
        root.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        setContentView(root);
        getWindow().getDecorView().setSystemUiVisibility(5894);
        video.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> resize(width, height));
        video.setOnTouchListener((v,e) -> touch(e));
        video.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture texture, int w, int h) {
                Surface surface = new Surface(texture);
                if (direct != null) {
                    direct.start(surface, events, new MirrorPreview.Listener() {
                        public void size(int x, int y) {
                            owner.runOnUiThread(() -> {
                                if (closed) return;
                                resize(x, y);
                                ready = true;
                                status.setVisibility(View.GONE);
                                reveal();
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
                reveal();
                new Thread(() -> controls(port, pin, token, id), "fullscreen-input").start();
            }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                if (!closed) dismiss();
                return true;
            }
            public void onSurfaceTextureSizeChanged(SurfaceTexture t, int w, int h) {}
            public void onSurfaceTextureUpdated(SurfaceTexture t) {}
        });
        setOnDismissListener(d -> done.run());
        restore = direct != null ? direct::close : () -> { if (!preview.expand(null)) failed.run(); };
    }

    private final Runnable restore;

    @Override public void dismiss() {
        if (!closed) {
            closed = true;
            bar.removeCallbacks(hide);
            events.clear();
            events.offer("end");
            restore.run();
            Socket socket = connection;
            if (socket != null) new Thread(() -> {
                try { socket.close(); } catch (Exception ignored) {}
            }, "touch-close").start();
        }
        super.dismiss();
    }

    private void reveal() {
        bar.setVisibility(View.VISIBLE);
        bar.removeCallbacks(hide);
        bar.postDelayed(hide, 3500);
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
        width = w;
        height = h;
        fit(video, w, h);
    }

    private void send(String line) {
        if (ready && !closed && !events.offer(line)) dismiss();
    }

    private boolean touch(MotionEvent e) {
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) reveal();
        if (!ready || closed) return true;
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
