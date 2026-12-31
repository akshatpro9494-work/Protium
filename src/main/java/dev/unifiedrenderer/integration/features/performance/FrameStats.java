package dev.unifiedrenderer.integration.features.performance;

import java.util.Arrays;

/** Frames per second: on average, and as the average of the slowest hundredth and thousandth of the frames. */
public record FrameStats(double average, double low1, double low01, int frames) {
    public static final FrameStats NONE = new FrameStats(0, 0, 0, 0);

    /** @param nanos how long each frame took; is sorted here */
    public static FrameStats of(long[] nanos) {
        if (nanos.length == 0) return NONE;
        Arrays.sort(nanos);
        return new FrameStats(rate(nanos, nanos.length), rate(nanos, part(nanos.length, 100)), rate(nanos, part(nanos.length, 1000)), nanos.length);
    }

    private static int part(int frames, int of) { return Math.max((frames + of - 1) / of, 1); }

    private static double rate(long[] sorted, int slowest) {
        long sum = 0;
        for (int i = sorted.length - slowest; i < sorted.length; i++) sum += sorted[i];
        return 1e9 * slowest / Math.max(sum, 1);
    }
}
