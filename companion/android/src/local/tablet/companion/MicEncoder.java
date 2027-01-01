package local.tablet.companion;

import android.media.MediaCodec;
import android.media.MediaFormat;
import java.io.*;
import java.nio.ByteBuffer;

/** Android's Opus encoder, with the same framed packet format as OpusInput. */
final class MicEncoder implements Closeable {
    private final MediaCodec encoder;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final DataOutputStream out;
    private final byte[] packet = new byte[8192];
    private final byte[] frame = new byte[960 * 4];
    private int used;
    private long pts;

    MicEncoder(OutputStream stream) throws IOException {
        out = new DataOutputStream(stream);
        MediaFormat format = MediaFormat.createAudioFormat("audio/opus", 48000, 2);
        format.setInteger(MediaFormat.KEY_BIT_RATE, 64000);
        encoder = MediaCodec.createEncoderByType("audio/opus");
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            out.writeInt(MicLink.MAGIC);
        } catch (IOException | RuntimeException e) { encoder.release(); throw e; }
    }

    private void drain(long wait) throws IOException {
        for (;;) {
            int slot = encoder.dequeueOutputBuffer(info, wait);
            wait = 0;
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                ByteBuffer header = encoder.getOutputFormat().getByteBuffer("csd-0");
                if (header == null || header.remaining() < 19) throw new IOException("Missing Opus header");
                out.writeLong(OpusInput.CONFIG);
                out.writeInt(19);
                header.get(packet, 0, 19);
                out.write(packet, 0, 19);
            } else if (slot < 0) return;
            else try {
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                    if (info.size > packet.length) throw new IOException("Invalid Opus packet");
                    encoder.getOutputBuffer(slot).get(packet, 0, info.size);
                    out.writeLong(Math.max(0, info.presentationTimeUs));
                    out.writeInt(info.size);
                    out.write(packet, 0, info.size);
                }
            } finally { encoder.releaseOutputBuffer(slot, false); }
        }
    }

    void write(byte[] pcm, int length) throws IOException {
        for (int offset = 0; offset < length;) {
            int n = Math.min(length - offset, frame.length - used);
            System.arraycopy(pcm, offset, frame, used, n);
            offset += n;
            used += n;
            if (used != frame.length) continue;
            int slot = encoder.dequeueInputBuffer(10000);
            if (slot < 0) {
                drain(10000);
                slot = encoder.dequeueInputBuffer(100000);
                if (slot < 0) throw new IOException("Opus encoder stalled");
            }
            encoder.getInputBuffer(slot).put(frame);
            encoder.queueInputBuffer(slot, 0, frame.length, pts, 0);
            pts += 20000;
            used = 0;
            drain(0);
        }
    }
    public void close() { encoder.release(); }
}
