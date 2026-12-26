package local.tablet.companion;

/** Bounded, single-reader FIFO. Socket and AudioTrack I/O never hold this lock. */
final class PcmQueue {
    static final int BYTES = 2 * LivePcm.BLOCK_BYTES;
    static final int CINEMA_PRIME = 56; // ~149 ms at 128 frames per block
    private final byte[][] blocks;
    private final int[] sizes;
    private int head, count;
    private boolean closed;
    private long dropped;

    PcmQueue() { this(12, BYTES); } // 64 ms of full capture blocks

    PcmQueue(int limit, int bytes) {
        blocks = new byte[limit][bytes];
        sizes = new int[limit];
    }

    synchronized long droppedFrames() { return dropped; }
    synchronized int depth() { return count; }
    synchronized void clear() { head = count = 0; }

    synchronized void reset() { clear(); dropped = 0; }

    // Quality playback only. After a delayed burst, keep 24 ms of recent
    // audio instead of replaying >150 ms on top of the output buffer.
    synchronized boolean trimQualityBacklog() {
        if (count <= 56) return false;
        while (count > 9) {
            dropped += sizes[head] / LivePcm.FRAME_BYTES;
            head = (head + 1) % blocks.length;
            count--;
        }
        return true;
    }

    synchronized void offer(byte[] data, int bytes) {
        if (closed) return;
        if (count == blocks.length) {
            dropped += sizes[head] / LivePcm.FRAME_BYTES;
            head = (head + 1) % blocks.length;
            count--;
        }
        int tail = (head + count) % blocks.length;
        System.arraycopy(data, 0, blocks[tail], 0, bytes);
        sizes[tail] = bytes;
        count++;
        notifyAll();
    }

    synchronized int take(byte[] dst) throws InterruptedException {
        while (!closed && count == 0) wait();
        return remove(dst);
    }

    // Recheck controls even if the network stalls while priming.
    synchronized int poll(byte[] dst, int minimum) throws InterruptedException {
        if (!closed && count < minimum) wait(20);
        if (!closed && count < minimum) return 0;
        return remove(dst);
    }

    private int remove(byte[] dst) {
        if (closed) return -1;
        int n = sizes[head];
        System.arraycopy(blocks[head], 0, dst, 0, n);
        head = (head + 1) % blocks.length;
        count--;
        return n;
    }

    synchronized void close() {
        closed = true;
        notifyAll();
    }
}
