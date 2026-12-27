package local.tablet.companion;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import org.json.JSONObject;

/** Negotiated v3 streams only. Positive lengths carry stereo PCM, negative lengths carry UTF-8 JSON. */
final class MediaFrames extends InputStream {
    static final int LIMIT = 49152;
    private final DataInputStream input;
    private final Consumer<byte[]> metadata;
    private int remaining;

    MediaFrames(DataInputStream input, Consumer<byte[]> metadata) {
        this.input = input;
        this.metadata = metadata;
    }

    @Override public int read(byte[] out, int start, int count) throws IOException {
        if (count == 0) return 0;
        while (remaining == 0) {
            int length = input.readInt();
            if (length == 0 || length < -LIMIT || length > 65536 || (length > 0 && length % 4 != 0))
                throw new IOException("Invalid media frame");
            if (length < 0) {
                byte[] json = new byte[-length];
                input.readFully(json);
                metadata.accept(json);
            } else remaining = length;
        }
        int n = input.read(out, start, Math.min(remaining, count));
        if (n < 0) throw new EOFException();
        remaining -= n;
        return n;
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) == 1 ? one[0] & 255 : -1;
    }

    static NowPlaying decode(byte[] bytes, NowPlaying previous) {
        try {
            JSONObject value = new JSONObject(new String(bytes, StandardCharsets.UTF_8));
            if (value.has("dump")) return NowPlaying.dump(value.getString("dump"), "PC bridge");
            return NowPlaying.parse(value, previous);
        } catch (Exception malformed) {
            return NowPlaying.unavailable("Unreadable media update from sender.");
        }
    }

    static void send(OutputStream stream, byte[] pending, byte[] data, int length) throws IOException {
        int n = pending == null ? 0 : pending.length;
        if (n > 0 && n <= LIMIT) {
            DataOutputStream frame = new DataOutputStream(stream);
            frame.writeInt(-n);
            frame.write(pending);
        }
        // Prefix in a single write so a small PCM block still needs only one TLS record.
        data[0] = (byte)(length >>> 24);
        data[1] = (byte)(length >>> 16);
        data[2] = (byte)(length >>> 8);
        data[3] = (byte)length;
        stream.write(data, 0, length + 4);
    }
}
