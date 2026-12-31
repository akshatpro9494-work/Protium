package dev.unifiedrenderer.integration.plain;

/**
 * The server sends new chunks in batches, and the game unpacks a whole batch in one frame, which takes longer than all else in it.
 * Here a frame stops after its share, and the next one goes on where it stopped. The share grows while chunks wait, so that a load
 * of them never piles up. The order of the packets stays. How many chunks the server sends does not change, because the game measures
 * that on the network thread.
 */
public final class ChunkPackets {
    /** Nanoseconds that a frame spends on packets before it leaves chunks to the next, the part of their wait that is added, and the longest wait: a tick. */
    private static final long SHARE = 150_000, GROWTH = 8, LATEST = 50_000_000;
    private static long started, leftAt;
    private static boolean chunk;

    private ChunkPackets() {}

    /** On the render thread, before the game handles the packets of a frame. */
    public static void start() {
        started = System.nanoTime();
        chunk = false;
    }

    /** The packet that was just handled held a chunk. */
    public static void handledChunk() { chunk = true; }

    /** Whether the packets that are left wait for the next frame. Only asked while there are any. */
    public static boolean enough() {
        if (!chunk) return false;
        chunk = false;
        long now = System.nanoTime();
        long waited = leftAt == 0 ? 0 : now - leftAt;
        if (waited >= LATEST || now - started < SHARE + waited / GROWTH) return false;
        if (leftAt == 0) leftAt = now;
        return true;
    }

    /** All packets are handled. */
    public static void done() { leftAt = 0; }
}
