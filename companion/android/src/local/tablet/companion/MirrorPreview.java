package local.tablet.companion;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** One foreground preview. The PC must prove a distinct Android device first. */
final class MirrorPreview {
    interface Listener {
        void frame(Bitmap image, CountDownLatch displayed);
        void ended(String reason);
    }

    private volatile Socket connection;
    private volatile boolean closed;

    static boolean eligible(JSONObject state) {
        return state != null && state.optBoolean("other") && state.optBoolean("video")
                && state.optBoolean("mirror") && state.optBoolean("liveVideo")
                && state.optBoolean("mirrorPreview")
                && state.optString("profile").matches("[A-Za-z0-9_-]{1,64}");
    }

    static boolean remote(String host) throws IOException {
        if (host.isEmpty()) return true; // USB has no network endpoint.
        if (!host.matches("[0-9.]{7,15}")) return false;
        InetAddress ip = InetAddress.getByName(host);
        return ip.getHostAddress().equals(host) && !ip.isLoopbackAddress()
                && !ip.isAnyLocalAddress() && NetworkInterface.getByInetAddress(ip) == null;
    }

    void start(int port, String pin, String token, String id, Listener listener) {
        new Thread(() -> {
            String reason = "Preview ended. Check the mirror and FFmpeg on the PC.";
            try (Socket socket = Link.socket(pin)) {
                connection = socket;
                if (closed) return;
                JSONObject ready = Link.send(socket, port, token + " target." + id + ".mirrorPreview");
                if (!ready.optBoolean("ready") || !remote(ready.getString("host"))) {
                    reason = "Cannot preview this device.";
                    return;
                }
                socket.setSoTimeout(12000);
                DataInputStream input = new DataInputStream(socket.getInputStream());
                byte[] bytes = new byte[512 * 1024];
                BitmapFactory.Options options = new BitmapFactory.Options();
                while (!closed) {
                    socket.getOutputStream().write(1);
                    socket.getOutputStream().flush();
                    int size = input.readInt();
                    if (size <= 0 || size > bytes.length) break;
                    input.readFully(bytes, 0, size);
                    options.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, size, options);
                    if (options.outWidth < 1 || options.outHeight < 1
                            || options.outWidth > 384 || options.outHeight > 384) break;
                    options.inJustDecodeBounds = false;
                    Bitmap frame = BitmapFactory.decodeByteArray(bytes, 0, size, options);
                    if (closed || frame == null) break;
                    CountDownLatch shown = new CountDownLatch(1);
                    listener.frame(frame, shown);
                    if (!shown.await(2, TimeUnit.SECONDS)) break;
                }
            } catch (Link.Rejected error) {
                reason = "Preview unavailable. Check device identity and PC permissions.";
            } catch (Exception unavailable) {
                // A failed stream never reconnects to a different target.
            } finally {
                if (!closed) listener.ended(reason);
            }
        }, "mirror-preview").start();
    }

    void close() {
        closed = true;
        Socket socket = connection;
        if (socket != null) try { socket.close(); } catch (IOException ignored) {}
    }
}
