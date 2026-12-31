package dev.unifiedrenderer.profiling;

import java.util.Arrays;
import java.util.OptionalDouble;

/** Statistics from measured positive durations. No interpolation or synthetic samples. */
public record FrameStatistics(int samples, double meanRateHz, double medianMs, double p95Ms,
                              double p99Ms, OptionalDouble p999Ms, double maxMs, OptionalDouble slowestOnePercentHz,
                              OptionalDouble slowestPointOnePercentHz) {
    public static FrameStatistics fromNanos(long[] durations) {
        if (durations.length == 0) throw new IllegalArgumentException("No measured samples");
        long[] sorted = durations.clone();
        double total = 0;
        for (long value : sorted) {
            if (value <= 0) throw new IllegalArgumentException("Durations must be positive");
            total += value;
        }
        Arrays.sort(sorted);
        return new FrameStatistics(sorted.length, 1e9 * sorted.length / total,
            nearestRank(sorted, .5) / 1e6, nearestRank(sorted, .95) / 1e6,
            nearestRank(sorted, .99) / 1e6,
            sorted.length >= 1000 ? OptionalDouble.of(nearestRank(sorted, 999, 1000) / 1e6) : OptionalDouble.empty(),
            sorted[sorted.length - 1] / 1e6,
            slowTail(sorted, 100), slowTail(sorted, 1000));
    }
    private static long nearestRank(long[] sorted, double quantile) {
        return sorted[Math.max(0, (int)Math.ceil(quantile * sorted.length) - 1)];
    }
    // Exact rational nearest rank avoids rounding an integral percentile rank upward.
    private static long nearestRank(long[] sorted, int numerator, int denominator) {
        long rank = ((long) sorted.length * numerator + denominator - 1L) / denominator;
        return sorted[(int) rank - 1];
    }
    // "1% low" is reciprocal of the mean duration of the slowest ceil(N/100) samples.
    // Less than 100 / 1000 samples cannot resolve the corresponding tail population.
    private static OptionalDouble slowTail(long[] sorted, int divisor) {
        if (sorted.length < divisor) return OptionalDouble.empty();
        int count = (sorted.length + divisor - 1) / divisor;
        double total = 0;
        for (int i = sorted.length - count; i < sorted.length; i++) total += sorted[i];
        return OptionalDouble.of(1e9 * count / total);
    }
}
