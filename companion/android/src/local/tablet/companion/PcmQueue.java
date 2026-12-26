package local.tablet.companion;

/** Each listener has a bounded queue. No TLS I/O ever holds this lock. */
final class PcmQueue {
    static final int BYTES = 2 * LivePcm.BLOCK_BYTES;
    private static final int LIMIT = 12; // 64 ms of full capture blocks
    private final byte[][] blocks = new byte[LIMIT][BYTES];
    private final int[] sizes = new int[LIMIT];
    private int head, count;
    private boolean closed;

    synchronized void offer(byte[] data, int bytes) {
        if (closed) return;
        if (count == LIMIT) {
            head = (head + 1) % LIMIT;
            count--;
        }
        int tail = (head + count) % LIMIT;
        System.arraycopy(data, 0, blocks[tail], 0, bytes);
        sizes[tail] = bytes;
        count++;
        notifyAll();
    }

    synchronized int take(byte[] dst) throws InterruptedException {
        while (!closed && count == 0) wait();
        if (closed) return -1;
        int n = sizes[head];
        System.arraycopy(blocks[head], 0, dst, 0, n);
        head = (head + 1) % LIMIT;
        count--;
        return n;
    }

    synchronized void close() {
        closed = true;
        notifyAll();
    }
}
