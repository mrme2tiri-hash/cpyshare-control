package local.tablet.companion;

import android.app.Activity;
import android.app.AlertDialog;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.IOException;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Direct manual input only. No editable credential, clipboard, autofill or retries. */
final class ManualKeys {
    private final Activity owner;
    private final AlertDialog dialog;
    private final LinearLayout pad;
    private final TextView message;
    private final ExecutorService sender = Executors.newSingleThreadExecutor();
    private volatile Socket connection;
    private volatile boolean closed;
    private boolean ready;
    private int count;

    ManualKeys(Activity activity, String name, String id, int port, String pin, String token) {
        owner = activity;
        LinearLayout body = column();
        message = new TextView(owner);
        message.setTextColor(new Palette(owner, Palette.dark(owner)).ink);
        message.setGravity(Gravity.CENTER);
        message.setText("Waking device and swiping up…");
        body.addView(message);
        pad = column();
        body.addView(pad);
        ScrollView scroll = new ScrollView(owner);
        scroll.addView(body);
        dialog = new AppDialog(owner).setTitle(name).setView(scroll)
                .setNegativeButton("Close", null).create();
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.setOnDismissListener(d -> stop());
        dialog.setOnKeyListener((d, code, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN || event.getRepeatCount() != 0) return false;
            if (code == KeyEvent.KEYCODE_DEL) { send(8); return true; }
            if (code == KeyEvent.KEYCODE_ENTER && event.getDeviceId() >= 0) { send(13); return true; }
            int value = event.getUnicodeChar();
            if (value < 32 || value > 126) return false;
            send(value);
            return true;
        });
        dialog.show();
        sender.execute(() -> {
            try {
                Socket socket = Link.socket(pin);
                connection = socket;
                if (closed) { socket.close(); return; }
                org.json.JSONObject hello = Link.send(socket, port, token + " target." + id + ".keypad");
                if (!hello.optBoolean("ready"))
                    throw new IOException();
                socket.setSoTimeout(6000);
                owner.runOnUiThread(() -> {
                    if (closed) return;
                    message.setText("Enter your PIN or password. Each key sends immediately.");
                    monitor = hello.optBoolean("monitor");
                    ready = true;
                    if (monitor) poll();
                    layout(0);
                });
            } catch (Exception failed) { fail(); }
        });
    }

    private LinearLayout column() {
        LinearLayout view = new LinearLayout(owner);
        view.setOrientation(LinearLayout.VERTICAL);
        view.setSaveEnabled(false);
        return view;
    }

    private LinearLayout row() {
        LinearLayout line = new LinearLayout(owner);
        pad.addView(line);
        return line;
    }

    private void button(LinearLayout line, String label, View.OnClickListener click) {
        Button b = new Button(owner);
        b.setAllCaps(false);
        b.setText(label);
        b.setTextSize(label.length() == 1 ? 22 : 14);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setFilterTouchesWhenObscured(true);
        b.setOnClickListener(click);
        int gap = Math.round(3 * owner.getResources().getDisplayMetrics().density);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.setMargins(gap, 0, gap, 0);
        line.addView(b, lp);
        Palette c = new Palette(owner, Palette.dark(owner));
        android.graphics.drawable.GradientDrawable surface = new android.graphics.drawable.GradientDrawable();
        surface.setCornerRadius(12 * gap);
        surface.setColor(label.equals("Enter") ? c.accent : c.fill);
        b.setTextColor(label.equals("Enter") ? c.onAccent : c.ink);
        b.setBackground(new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x447f7f7f), surface, null));
        b.setPadding(0,0,0,0);
        b.setMinHeight(Math.round(50 * owner.getResources().getDisplayMetrics().density));
        b.setStateListAnimator(null);
        AppDialog.navigation(b, Palette.dark(owner));
    }

    private void layout(int page) {
        pad.removeAllViews();
        LinearLayout mode = row();
        button(mode, page == 0 ? "Password" : "PIN", v -> layout(page == 0 ? 1 : 0));
        if (page != 0) {
            button(mode, page == 1 ? "ABC" : "abc", v -> layout(page == 1 ? 2 : 1));
            button(mode, page == 3 ? "More" : "123 #+", v -> layout(page == 3 ? 4 : 3));
        }
        String alphabet = page == 0 ? "123456789" : page == 1 ? "abcdefghijklmnopqrstuvwxyz"
                : page == 2 ? "ABCDEFGHIJKLMNOPQRSTUVWXYZ" : page == 3 ? "0123456789!@#$%^&*()-_+=."
                : "[]{};:'\"\\|,<>/?`~";
        int columns = page == 0 ? 3 : 5;
        LinearLayout line = null;
        for (int i = 0; i < alphabet.length(); i++) {
            if (i % columns == 0) line = row();
            char key = alphabet.charAt(i);
            button(line, Character.toString(key), v -> send(key));
        }
        line = row();
        button(line, "Delete", v -> send(8));
        button(line, page == 0 ? "0" : "Space", v -> send(page == 0 ? '0' : ' '));
        button(line, "Enter", v -> send(13));
    }

    private boolean monitor;
    private void poll() {
        pad.postDelayed(() -> { if (!closed && ready) send(127); }, 500);
    }

    private void send(int key) {
        if (closed || !ready) return;
        // Acknowledge in order on one socket. Closing discards unsent events.
        if (key == 13 && !monitor) ready = false;
        sender.execute(() -> {
            if (closed) return;
            try {
                Socket socket = connection;
                socket.getOutputStream().write(key);
                socket.getOutputStream().flush();
                org.json.JSONObject reply = Link.readReply(socket);
                if (reply.optBoolean("unlocked")) {
                    owner.runOnUiThread(this::close);
                    return;
                }
                if (!reply.optBoolean(key == 127 ? "locked" : "sent")) throw new IOException();
                owner.runOnUiThread(() -> {
                    if (closed) return;
                    if (key == 127) { poll(); return; }
                    if (key == 13) {
                        if (!monitor) close();
                        else { count = 0; message.setText("Waiting for unlock…"); }
                        return;
                    }
                    count = Math.max(0, count + (key == 8 ? -1 : 1));
                    StringBuilder dots = new StringBuilder();
                    for (int i = 0; i < Math.min(count, 20); i++) dots.append("● ");
                    message.setText(count == 0 ? "Each key sends immediately" : dots.toString());
                });
            } catch (Exception failed) { fail(); }
        });
    }

    private void fail() {
        stop();
        owner.runOnUiThread(() -> {
            pad.removeAllViews();
            message.setText("Input ended. Check the tablet lock screen and USB or Wireless debugging.");
        });
    }

    private void stop() {
        closed = true;
        sender.shutdownNow();
        Socket socket = connection;
        if (socket != null) new Thread(() -> { try { socket.close(); } catch (IOException ignored) {} }, "keypad-close").start();
    }

    void close() {
        stop();
        dialog.dismiss();
    }
}
