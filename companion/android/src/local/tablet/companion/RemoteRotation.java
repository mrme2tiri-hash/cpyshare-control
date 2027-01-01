package local.tablet.companion;

import android.content.Context;
import com.tananaev.adblib.AdbConnection;
import com.tananaev.adblib.AdbStream;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** One rotation shell per playback connection, independent of the video transport. */
final class RemoteRotation {
    private final Context app;
    private final AdbConnection adb;
    private AdbStream shell;
    private BufferedReader replies;
    private final AtomicBoolean busy = new AtomicBoolean();
    volatile boolean changed;

    RemoteRotation(Context app, AdbConnection adb) {
        this.app = app;
        this.adb = adb;
    }

    private String script() throws IOException {
        StringBuilder text = new StringBuilder("exec:");
        try (BufferedReader input = new BufferedReader(new InputStreamReader(
                app.getAssets().open("rotation.sh"), StandardCharsets.UTF_8))) {
            String line;
            while ((line = input.readLine()) != null) text.append(line).append('\n');
        }
        return text.toString();
    }

    boolean busy() { return busy.get(); }

    void request(boolean restore, Consumer<Boolean> complete) {
        if (!busy.compareAndSet(false, true)) return;
        new Thread(() -> {
            boolean ok = false;
            try {
                if (shell == null || shell.isClosed()) {
                    shell = adb.open(script());
                    replies = new BufferedReader(new InputStreamReader(
                            LocalAdb.reader(shell, null), StandardCharsets.US_ASCII));
                }
                shell.write((restore ? "restore\n" : "turn\n").getBytes(StandardCharsets.US_ASCII));
                ok = (restore ? "restored" : "turned").equals(replies.readLine());
                if (ok) changed = !restore;
            } catch (Exception unavailable) {
                if (shell != null) try { shell.close(); } catch (IOException ignored) {}
                shell = null;
                changed = false;
            } finally {
                AppLog.event(app, "Remote rotation · " + (restore ? "restore" : "turn")
                        + (ok ? " confirmed" : " unavailable"));
                busy.set(false);
                complete.accept(ok);
            }
        }, "direct-rotation").start();
    }
}
