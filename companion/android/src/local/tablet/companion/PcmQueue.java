package local.tablet.companion;

/** Bounded, single-reader FIFO. Socket and AudioTrack I/O never hold this lock. */
final class PcmQueue {
    static final int BYTES = 2 * LivePcm.BLOCK_BYTES;
    private final byte[][] blocks;
    private final int[] sizes;
    private int head, count;
    private boolean closed;
    private long dropped, quietDropped;
    private final boolean[] quiet;

    PcmQueue() { this(24, BYTES); } // 128 ms of full capture blocks

    PcmQueue(int limit, int bytes) {
        blocks = new byte[limit][bytes];
        sizes = new int[limit];
        quiet = new boolean[limit];
    }

    synchronized long droppedFrames() { return dropped; }
    synchronized boolean isClosed() { return closed; }
    synchronized int depth() { return count; }
    synchronized void clear() { head = count = 0; }

    synchronized long quietDroppedFrames() { return quietDropped; }
    synchronized void reset() { clear(); dropped = quietDropped = 0; }

    void offer(byte[] data, int bytes) { offer(data, bytes, false); }

    synchronized void offer(byte[] data, int bytes, boolean silent) {
        if (closed) return;
        if (count == blocks.length) {
            int frames = sizes[head] / LivePcm.FRAME_BYTES;
            dropped += frames;
            if (quiet[head]) quietDropped += frames;
            head = (head + 1) % blocks.length;
            count--;
        }
        int tail = (head + count) % blocks.length;
        System.arraycopy(data, 0, blocks[tail], 0, bytes);
        sizes[tail] = bytes;
        quiet[tail] = silent;
        count++;
        notifyAll();
    }

    // Take a complete tempo window atomically so a concurrent reset cannot
    // splice together samples from opposite sides of a pause or live sync.
    synchronized boolean takeWindow(byte[] dst) {
        int n = dst.length / LivePcm.BLOCK_BYTES;
        if (closed || count < n) return false;
        for (int i = 0; i < n; i++) {
            if (sizes[(head + i) % blocks.length] != LivePcm.BLOCK_BYTES) return false;
        }
        for (int i = 0; i < n; i++) {
            System.arraycopy(blocks[head], 0, dst, i * LivePcm.BLOCK_BYTES, LivePcm.BLOCK_BYTES);
            head = (head + 1) % blocks.length;
        }
        count -= n;
        return true;
    }

    synchronized int take(byte[] dst) throws InterruptedException {
        while (!closed && count == 0) wait();
        return remove(dst);
    }

    // Recheck controls even if the network stalls while priming.
    synchronized int poll(byte[] dst, int minimum) throws InterruptedException {
        if (!closed && count < minimum) {
            wait(20);
            // Recheck the device underrun count and any pending controls
            // before writing the first packet after an empty interval.
            return closed ? -1 : 0;
        }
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
