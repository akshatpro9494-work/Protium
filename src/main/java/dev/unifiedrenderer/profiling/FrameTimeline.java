package dev.unifiedrenderer.profiling;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Development only: where the time of every single client iteration went, one row each, so a slow frame can be traced to
 * its cause. Render thread only; does nothing unless {@code unifiedrenderer.passTimings} is set.
 */
public final class FrameTimeline {
    public static final boolean ENABLED = Boolean.getBoolean("unifiedrenderer.passTimings");
    private static final int COLUMNS = 128, CHUNK = 4096;

    private static final Map<String, Integer> columns = new LinkedHashMap<>();
    private static final List<float[]> cells = new ArrayList<>();
    private static final List<long[]> starts = new ArrayList<>();
    private static final List<GarbageCollectorMXBean> collectors = ENABLED ? ManagementFactory.getGarbageCollectorMXBeans() : List.of();
    /** Relates {@link System#nanoTime()} to the clock of outside monitors. */
    private static final long EPOCH_MILLIS = System.currentTimeMillis(), EPOCH_NANOS = System.nanoTime();
    private static int rows;
    private static long lap, collected;

    private FrameTimeline() {}

    public static void beginFrame() {
        if (!ENABLED) return;
        if (rows % CHUNK == 0) {
            cells.add(new float[CHUNK * COLUMNS]);
            starts.add(new long[CHUNK]);
        }
        rows++;
        lap = System.nanoTime();
        starts.getLast()[(rows - 1) % CHUNK] = lap;
        long total = 0;
        for (var collector : collectors) total += collector.getCollectionTime();
        // The collections of the iteration before this one.
        if (rows > 1) add(rows - 2, "gc", total - collected);
        collected = total;
    }

    /** The time since the preceding lap belongs to {@code stage}. */
    public static void lap(String stage) {
        if (!ENABLED || rows == 0) return;
        long now = System.nanoTime();
        add(rows - 1, stage, (now - lap) / 1e6);
        lap = now;
    }

    /** The time since {@code start}, as a part of a stage that is measured as a whole too. */
    public static void since(long start, String part) {
        if (ENABLED) add(row(), part, (System.nanoTime() - start) / 1e6);
    }

    /** The current row, for values that arrive later. */
    public static int row() { return rows - 1; }

    public static void add(int row, String column, double value) {
        if (!ENABLED || row < 0) return;
        Integer index = columns.get(column);
        if (index == null) {
            if (columns.size() == COLUMNS) throw new IllegalStateException("Too many timeline columns");
            columns.put(column, index = columns.size());
        }
        cells.get(row / CHUNK)[row % CHUNK * COLUMNS + index] += (float) value;
    }

    /** Milliseconds since 1970 for a {@link System#nanoTime()} value. */
    public static double epochMillis(long nanos) { return EPOCH_MILLIS + (nanos - EPOCH_NANOS) / 1e6; }

    public static void write(Path target) throws IOException {
        if (!ENABLED) return;
        try (var out = Files.newBufferedWriter(target)) {
            out.write("start_epoch_ms," + String.join(",", columns.keySet()) + "\n");
            for (int row = 0; row < rows; row++) {
                var line = new StringBuilder(String.format(Locale.ROOT, "%.4f", epochMillis(starts.get(row / CHUNK)[row % CHUNK])));
                for (int i = 0; i < columns.size(); i++) line.append(',').append(cells.get(row / CHUNK)[row % CHUNK * COLUMNS + i]);
                out.write(line.append('\n').toString());
            }
        }
    }
}
