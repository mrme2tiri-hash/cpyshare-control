package local.tablet.companion;

import android.content.Context;
import java.io.*;
import java.util.concurrent.ArrayBlockingQueue;
import javax.net.ssl.*;

/** A one-use microphone stream attached to a single ADB media source. */
final class MicLink implements Closeable {
    static final String OPUS = "cpyshare-mic/1";
    static final int MAGIC = 0x4d494331;
    private final SSLSocket socket;
    private final ArrayBlockingQueue<byte[]> blocks = new ArrayBlockingQueue<>(30);
    private volatile boolean closed;
    private boolean primed;

    MicLink(AudioInvite invite) throws Exception {
        socket = (SSLSocket)Link.socket(invite.pin);
    }

    DataInputStream connect(Context app, AudioInvite invite) throws Exception {
        if (invite.bridge || invite.minutes != 0) throw new IOException("Use a fresh microphone invite");
        ShareNetwork.connect(app, socket, invite.address, invite.port, 5000);
        socket.setSoTimeout(6000);
        socket.setTcpNoDelay(true);
        SSLParameters params = socket.getSSLParameters();
        params.setApplicationProtocols(new String[]{OPUS});
        socket.setSSLParameters(params);
        socket.startHandshake();
        if (!OPUS.equals(socket.getApplicationProtocol())) throw new IOException("Choose Microphone only on sender");
        socket.getOutputStream().write(invite.request());
        DataInputStream input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        if (input.readInt() != MAGIC) throw new IOException("Missing microphone header");
        return input;
    }

    void start(DataInputStream stream, Runnable ended) {
        new Thread(() -> {
            try (OpusInput decoder = new OpusInput(stream)) {
                DataInputStream pcm = new DataInputStream(decoder);
                while (!closed) {
                    byte[] data = new byte[LivePcm.BLOCK_BYTES];
                    pcm.readFully(data);
                    if (!blocks.offer(data)) {
                        blocks.poll();
                        blocks.offer(data);
                    }
                }
            } catch (IOException | RuntimeException e) {
                if (!closed) ended.run();
            } finally { close(); }
        }, "adb-microphone").start();
    }

    void mix(byte[] data, int media, int mic) {
        if (!primed && blocks.size() >= 10) primed = true;
        byte[] voice = primed ? blocks.poll() : null;
        if (voice == null) primed = false;
        mixStereo(data, voice, media, mic);
    }

    static void mixStereo(byte[] data, byte[] voice, int media, int mic) {
        for (int i = 0; i < data.length; i += 2) {
            int v = voice == null ? 0 : SenderMix.sample(voice, i);
            int sum = (SenderMix.sample(data, i) * media + v * mic) / 100;
            int value = Math.max(-32768, Math.min(32767, sum));
            data[i] = (byte)value;
            data[i+1] = (byte)(value >> 8);
        }
    }

    public void close() {
        closed = true;
        try { socket.close(); } catch (IOException ignored) {}
    }
}
