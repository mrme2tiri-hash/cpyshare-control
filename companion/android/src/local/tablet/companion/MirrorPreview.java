package local.tablet.companion;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.view.Surface;
import android.view.TextureView;
import java.nio.ByteBuffer;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import org.json.JSONObject;

/** One foreground preview. The PC must prove a distinct Android device first. */
final class MirrorPreview {
    interface Listener {
        void size(int width, int height);
        default void reconnecting() {}
        void ended(String reason);
    }

    private volatile Socket connection;
    private volatile boolean closed;
    private MediaCodec decoder;
    private Surface inline, expanded;

    synchronized boolean expand(Surface next) {
        if (closed || decoder == null) return false;
        try {
            decoder.setOutputSurface(next != null ? next : inline);
            if (expanded != null) expanded.release();
            expanded = next;
            return true;
        } catch (RuntimeException unavailable) {
            close();
            return false;
        }
    }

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

    void start(int port, String pin, String token, String id, TextureView view, Listener listener) {
        TextureView.SurfaceTextureListener callbacks = new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture texture, int w, int h) {
                stream(port, pin, token, id, new Surface(texture), listener);
            }
            public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
                close();
                listener.ended("Preview closed.");
                return true;
            }
            public void onSurfaceTextureUpdated(SurfaceTexture texture) {}
            public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int w, int h) {}
        };
        view.setSurfaceTextureListener(callbacks);
        if (view.isAvailable()) callbacks.onSurfaceTextureAvailable(view.getSurfaceTexture(), 0, 0);
    }

    private void stream(int port, String pin, String token, String id, Surface surface, Listener listener) {
        new Thread(() -> {
            String reason = "Preview ended. Check the mirror and update the PC client.";
            try (Socket socket = Link.socket(pin)) {
                connection = socket;
                if (closed) return;
                JSONObject ready = Link.send(socket, port, token + " target." + id + ".mirrorPreview");
                if (!ready.optBoolean("ready") || !remote(ready.getString("host"))) {
                    reason = "Cannot preview this device.";
                    return;
                }
                if (!"avc".equals(ready.optString("codec"))) return;
                socket.setSoTimeout(0); // A static screen may produce no packets.
                socket.getOutputStream().write(1);
                socket.getOutputStream().flush();
                decode(new DataInputStream(socket.getInputStream()), surface, listener);
            } catch (Link.Rejected error) {
                reason = "Preview unavailable. Check device identity and PC permissions.";
            } catch (Exception unavailable) {
                // A failed stream never reconnects to a different target.
            } finally {
                surface.release();
                if (!closed) listener.ended(reason);
            }
        }, "mirror-preview").start();
    }

    private static byte[] packet(DataInputStream input, int limit) throws IOException {
        int size = input.readInt();
        if (size <= 0 || size > limit) throw new IOException("Invalid AVC packet");
        byte[] bytes = new byte[size];
        input.readFully(bytes);
        return bytes;
    }

    private void decode(DataInputStream input, Surface surface, Listener listener) throws Exception {
        int width = input.readInt(), height = input.readInt();
        if (width <= 0 || height <= 0 || width > 8192 || height > 8192) return;
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(packet(input, 65536)));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(packet(input, 65536)));
        MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
        try {
            codec.configure(format, surface, null, 0);
            codec.start();
            synchronized (this) { decoder = codec; inline = surface; }
            listener.size(width, height);
            // Drain independently so the last picture renders even on an idle screen.
            Thread output = new Thread(() -> {
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                try {
                    while (!Thread.currentThread().isInterrupted() && !closed) {
                        int index = codec.dequeueOutputBuffer(info, 20000);
                        if (index >= 0) codec.releaseOutputBuffer(index, true);
                        else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            MediaFormat f = codec.getOutputFormat();
                            listener.size(f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT));
                        }
                    }
                } catch (RuntimeException error) {
                    try { connection.close(); } catch (IOException ignored) {}
                }
            }, "preview-render");
            output.start();
            try {
                while (!closed && output.isAlive()) {
                    byte[] data = packet(input, 8388608);
                    int index;
                    do {
                        if (closed || !output.isAlive()) return;
                        index = codec.dequeueInputBuffer(20000);
                    } while (index < 0);
                    codec.getInputBuffer(index).put(data);
                    codec.queueInputBuffer(index, 0, data.length, System.nanoTime() / 1000, 0);
                }
            } finally {
                output.interrupt();
                output.join();
            }
        } finally {
            synchronized (this) {
                decoder = null;
                codec.release();
                if (expanded != null) expanded.release();
                expanded = null;
            }
        }
    }

    void close() {
        closed = true;
        Socket socket = connection;
        // Conscrypt may write TLS close_notify. Never do network I/O on the UI thread.
        if (socket != null) new Thread(() -> {
            try { socket.close(); } catch (IOException ignored) {}
        }, "preview-close").start();
    }
}
