package dev.unifiedrenderer.integration.features.performance;

/** When the last frames came. The render thread writes; another one reads and may miss the newest. */
final class FrameTimes {
    private static final int ROOM = 1 << 17;
    private final long[] ends = new long[ROOM];
    private volatile int count, begin;

    void frame() {
        int at = count;
        ends[at & ROOM - 1] = System.nanoTime();
        count = at + 1;
    }

    int count() { return count; }

    /** The time until the next frame is none that anybody waited for. */
    void pause() { begin = count; }

    /** What the frames after number {@code first} took, but not longer ago than {@code nanos}. */
    long[] since(int first, long nanos) {
        first = Math.max(first, begin);
        int last = count - 1, from = last;
        long oldest = System.nanoTime() - nanos;
        while (from > first && last - from < ROOM - 1024 && ends[from - 1 & ROOM - 1] > oldest) from--;
        var took = new long[Math.max(last - from, 0)];
        for (int i = 0; i < took.length; i++) took[i] = ends[from + i + 1 & ROOM - 1] - ends[from + i & ROOM - 1];
        return took;
    }
}
