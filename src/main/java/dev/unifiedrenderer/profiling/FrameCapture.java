package dev.unifiedrenderer.profiling;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Locale;
import java.util.OptionalDouble;

/** Opt-in bounded measurement of Minecraft.runTick wall time, NOT GPU frame time. */
public final class FrameCapture {
    private static final String DESTINATION = System.getProperty("unifiedrenderer.frameReport");
    private static final int CAPACITY = 120_000;
    private static final long[] SAMPLES = DESTINATION == null ? null : new long[CAPACITY];
    private static final int WARMUP = Math.max(0, Integer.getInteger("unifiedrenderer.warmupFrames", 120));
    private static long started;
    private static int count, iterations;
    private static long dropped;
    private static boolean written;
    private FrameCapture() {}

    public static void beginFrame() {
        if (SAMPLES != null) started = System.nanoTime();
    }
    public static void endFrame() {
        if (SAMPLES == null || started == 0) return;
        long duration = System.nanoTime() - started;
        started = 0;
        if (iterations++ < WARMUP) return;
        if (duration <= 0 || count == CAPACITY) { dropped++; return; }
        SAMPLES[count++] = duration;
    }
    public static void writeReport() {
        if (SAMPLES == null || written) return;
        written = true;
        try {
            Path target = Path.of(DESTINATION).toAbsolutePath();
            Files.createDirectories(target.getParent());
            StringBuilder csv = new StringBuilder("sample,run_tick_wall_ns\n");
            for (int i = 0; i < count; i++) csv.append(i).append(',').append(SAMPLES[i]).append('\n');
            writeAtomic(target.resolveSibling(target.getFileName() + ".csv"), csv.toString());
            String metrics = "null";
            if (count > 0) {
                var stats = FrameStatistics.fromNanos(Arrays.copyOf(SAMPLES, count));
                metrics = String.format(Locale.ROOT,
                    "{\"meanIterationRateHz\":%.9f,\"medianMs\":%.9f,\"p95Ms\":%.9f,\"p99Ms\":%.9f,\"p999Ms\":%s,\"maxMs\":%.9f,\"slowestOnePercentHz\":%s,\"slowestPointOnePercentHz\":%s}",
                    stats.meanRateHz(), stats.medianMs(), stats.p95Ms(), stats.p99Ms(), number(stats.p999Ms()), stats.maxMs(),
                    number(stats.slowestOnePercentHz()), number(stats.slowestPointOnePercentHz()));
            }
            String json = "{\n  \"schemaVersion\":1,\n  \"measurement\":\"Minecraft.runTick wall time including pacing\",\n"
                + "  \"acceptanceBenchmark\":false,\n  \"scene\":\"unspecified; inspect run log\",\n"
                + "  \"gpuTime\":null,\n  \"shaderPack\":null,\n  \"unifiedRendererActive\":false,\n"
                + "  \"samples\":" + count + ",\n  \"warmupFramesRequested\":" + WARMUP
                + ",\n  \"warmupFramesDiscarded\":" + Math.min(iterations, WARMUP)
                + ",\n  \"droppedSamples\":" + dropped + ",\n  \"metrics\":" + metrics + "\n}\n";
            writeAtomic(target, json);
        } catch (IOException | RuntimeException failure) {
            System.err.println("Protium frame-report export failed: " + failure);
        }
    }
    private static String number(OptionalDouble value) {
        return value.isPresent() ? Double.toString(value.getAsDouble()) : "null";
    }
    private static void writeAtomic(Path target, String content) throws IOException {
        Path temp = Files.createTempFile(target.getParent(), ".unified-report-", ".tmp");
        try {
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try { Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException e) { Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(temp); }
    }
}
