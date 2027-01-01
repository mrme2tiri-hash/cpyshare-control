package local.tablet.companion;

import android.media.MediaCodec;
import android.media.MediaFormat;
import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;

/** scrcpy 5 framed Opus to the receiver's 48 kHz stereo PCM16 input. */
final class OpusInput extends InputStream {
    static final class CodecFailure extends IOException {
        CodecFailure(String message) { super(message); }
    }

    static final long CONFIG = 1L << 62;
    private final DataInputStream source;
    private final MediaCodec decoder;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final byte[] packet = new byte[8192];
    private final byte[] samples = new byte[5760 * 4];
    private int pos, end;
    private long reading;
    private int maxRead, maxCodec;

    synchronized int[] sampleTimes() {
        int[] times = {maxRead, maxCodec};
        maxRead = maxCodec = 0;
        return times;
    }

    static int size(DataInputStream in, long flags, boolean config) throws IOException {
        int n = in.readInt();
        if (flags < 0 || ((flags & CONFIG) != 0) != config || n <= 0 || n > 8192)
            throw new CodecFailure("Invalid Opus frame from sharing device. Try PCM.");
        return n;
    }

    private static ByteBuffer nanos(long value) {
        ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.nativeOrder());
        b.putLong(value);
        b.flip();
        return b;
    }

    OpusInput(DataInputStream in) throws IOException {
        source = in;
        // scrcpy may send a four-byte disabled-stream marker instead of OpusHead.
        int first = in.readInt();
        if (first == 0 || first == 1)
            throw new CodecFailure("Sharing device could not start Opus audio. Try PCM.");
        long flags = ((long)first << 32) | (in.readInt() & 0xffffffffL);
        byte[] header = new byte[size(in, flags, true)];
        in.readFully(header);
        if (header.length < 19 || !"OpusHead".equals(new String(header, 0, 8, StandardCharsets.US_ASCII))
                || header[9] != 2) throw new CodecFailure("Sharing device did not send stereo Opus. Try PCM.");
        int skip = (header[10] & 255) | ((header[11] & 255) << 8);
        MediaFormat f = MediaFormat.createAudioFormat("audio/opus", 48000, 2);
        f.setByteBuffer("csd-0", ByteBuffer.wrap(header));
        f.setByteBuffer("csd-1", nanos(skip * 1000000000L / 48000));
        f.setByteBuffer("csd-2", nanos(80000000L));
        try { decoder = MediaCodec.createDecoderByType("audio/opus"); }
        catch (IOException unavailable) { throw new CodecFailure("Opus decoder unavailable on listening device. Try PCM."); }
        try {
            decoder.configure(f, null, null, 0);
            decoder.start();
        } catch (RuntimeException error) { decoder.release(); throw error; }
    }


    private void decode() throws IOException {
        long start = System.nanoTime();
        reading = 0;
        decodeBlock();
        synchronized (this) {
            maxCodec = Math.max(maxCodec, (int)((System.nanoTime() - start - reading) / 1000000));
        }
    }

    private void decodeBlock() throws IOException {
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException();
            int index = decoder.dequeueOutputBuffer(info, 0);
            if (index >= 0) {
                try {
                    if (info.size == 0) continue;
                    if (info.size > samples.length || info.size % 4 != 0) throw new CodecFailure("Unsupported Opus decoder output or packet. Try PCM.");
                    ByteBuffer b = decoder.getOutputBuffer(index);
                    b.position(info.offset);
                    b.get(samples, 0, info.size);
                    pos = 0;
                    end = info.size;
                    return;
                } finally { decoder.releaseOutputBuffer(index, false); }
            }
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat f = decoder.getOutputFormat();
                if (f.getInteger("sample-rate") != 48000 || f.getInteger("channel-count") != 2
                        || f.getInteger("pcm-encoding", 2) != 2) throw new CodecFailure("Unsupported Opus decoder output or packet. Try PCM.");
                continue;
            }
            int slot = decoder.dequeueInputBuffer(5000);
            if (slot < 0) continue;
            long before = System.nanoTime();
            long flags = source.readLong();
            int n = size(source, flags, false);
            source.readFully(packet, 0, n);
            long wait = System.nanoTime() - before;
            reading += wait;
            synchronized (this) { maxRead = Math.max(maxRead, (int)(wait / 1000000)); }
            ByteBuffer input = decoder.getInputBuffer(slot);
            input.clear();
            if (n > input.remaining()) throw new CodecFailure("Unsupported Opus decoder output or packet. Try PCM.");
            input.put(packet, 0, n);
            decoder.queueInputBuffer(slot, 0, n, flags & ((1L << 61) - 1), 0);
        }
    }

    @Override public int read(byte[] out, int start, int count) throws IOException {
        if (count == 0) return 0;
        if (pos == end) decode();
        int n = Math.min(end - pos, count);
        System.arraycopy(samples, pos, out, start, n);
        pos += n;
        return n;
    }
    @Override public int read() throws IOException {
        if (pos == end) decode();
        return samples[pos++] & 255;
    }
    @Override public void close() { decoder.release(); }
}
