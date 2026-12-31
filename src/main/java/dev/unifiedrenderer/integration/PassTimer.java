package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.unifiedrenderer.profiling.FrameTimeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceProperties;

/**
 * Measures the GPU time of each pass and the CPU time spent recording, when {@code unifiedrenderer.passTimings} is set.
 * Results are read several frames later, so the game never waits for them.
 */
final class PassTimer implements AutoCloseable {
    /** More than the two frames the game keeps in flight. */
    private static final int SLOTS = 4, MARKS = 64;

    private static final class Total { long samples; double sum, max; }

    /** Growing list of milliseconds. */
    private static final class Samples {
        private float[] values = new float[1024];
        private int size;

        void add(double value) {
            if (size == values.length) values = Arrays.copyOf(values, size * 2);
            values[size++] = (float) value;
        }

        Map<String, Object> summary() {
            if (size == 0) return Map.of("samples", 0);
            var sorted = Arrays.copyOf(values, size);
            Arrays.sort(sorted);
            double sum = 0;
            for (float value : sorted) sum += value;
            return Map.of("samples", size, "meanMs", sum / size, "medianMs", sorted[size / 2],
                    "p95Ms", sorted[(int) (size * .95)], "p99Ms", sorted[(int) (size * .99)], "maxMs", sorted[size - 1]);
        }
    }

    private final boolean enabled;
    private final GpuQueryPool[] pools = new GpuQueryPool[SLOTS];
    private final List<List<String>> names = new ArrayList<>();
    private final Map<String, Total> passes = new LinkedHashMap<>();
    private final Samples gpu = new Samples(), cpu = new Samples(), interval = new Samples();
    private VulkanCommandEncoder encoder;
    private double millisPerTick;
    private final int[] rows = new int[SLOTS];
    private long frame, cpuStart, lastStart, lastMark;
    private int slot;
    /** Marks of each slot that belong to the native frame; one more follows when the game is done. */
    private final int[] nativeMarks = new int[SLOTS];
    private long lastEnd;

    private PassTimer(boolean enabled) {
        this.enabled = enabled;
        for (int i = 0; i < SLOTS; i++) names.add(new ArrayList<>());
    }

    static PassTimer none() { return new PassTimer(false); }
    static PassTimer requested() { return new PassTimer(Boolean.getBoolean("unifiedrenderer.passTimings")); }

    void beginFrame() {
        if (!enabled) return;
        if (encoder == null) initialize();
        cpuStart = lastMark = System.nanoTime();
        if (lastStart != 0) interval.add((cpuStart - lastStart) / 1e6);
        lastStart = cpuStart;
        slot = (int) (frame++ % SLOTS);
        collect(slot);
        rows[slot] = FrameTimeline.row();
        encoder.writeTimestamp(pools[slot], 0);
    }

    /** Everything recorded since the preceding mark belongs to {@code name}. */
    void mark(String name) {
        if (!enabled) return;
        var marks = names.get(slot);
        marks.add(name);
        encoder.writeTimestamp(pools[slot], marks.size());
        long now = System.nanoTime();
        FrameTimeline.add(rows[slot], "cpu " + name, (now - lastMark) / 1e6);
        lastMark = now;
    }

    void endFrame() {
        if (!enabled) return;
        nativeMarks[slot] = names.get(slot).size();
        cpu.add((System.nanoTime() - cpuStart) / 1e6);
    }

    /** The game has drawn its interface and copied the picture to the window; nothing else follows in this submission. */
    void gameDone() {
        if (!enabled || encoder == null) return;
        var marks = names.get(slot);
        if (marks.isEmpty() || marks.size() != nativeMarks[slot]) return;
        marks.add("game after the world");
        encoder.writeTimestamp(pools[slot], marks.size());
    }

    /** The next frame interval would include time without native frames. */
    void interrupted() { lastStart = 0; }

    private void collect(int slot) {
        var marks = names.get(slot);
        if (marks.isEmpty()) return;
        var values = pools[slot].getValues(0, marks.size() + 1);
        if (Arrays.stream(values).allMatch(java.util.OptionalLong::isPresent)) {
            for (int i = 0; i < marks.size(); i++) {
                double millis = (values[i + 1].getAsLong() - values[i].getAsLong()) * millisPerTick;
                var total = passes.computeIfAbsent(marks.get(i), key -> new Total());
                total.samples++;
                total.sum += millis;
                total.max = Math.max(total.max, millis);
                FrameTimeline.add(rows[slot], "gpu " + marks.get(i), millis);
            }
            // The end of the frame before to the start of this one: what the game draws before the world, and waiting.
            if (lastEnd != 0) FrameTimeline.add(rows[slot], "gpu between frames", (values[0].getAsLong() - lastEnd) * millisPerTick);
            lastEnd = values[marks.size()].getAsLong();
            double whole = (values[nativeMarks[slot]].getAsLong() - values[0].getAsLong()) * millisPerTick;
            gpu.add(whole);
            FrameTimeline.add(rows[slot], "gpu", whole);
        }
        marks.clear();
    }

    private void initialize() {
        var backend = RendererDiagnostics.borrowedVulkanDevice();
        encoder = backend.createCommandEncoder();
        for (int i = 0; i < SLOTS; i++) pools[i] = RenderSystem.getDevice().createTimestampQueryPool(MARKS);
        try (var stack = MemoryStack.stackPush()) {
            var properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(backend.vkDevice().getPhysicalDevice(), properties);
            millisPerTick = properties.limits().timestampPeriod() / 1e6;
        }
    }

    Map<String, Object> report() {
        if (!enabled) return Map.of("status", "NOT RUN");
        var gpuPasses = new LinkedHashMap<String, Object>();
        passes.forEach((name, total) -> gpuPasses.put(name, Map.of("meanMs", total.sum / total.samples, "maxMs", total.max)));
        var result = new LinkedHashMap<String, Object>();
        result.put("gpuNativeFrame", gpu.summary());
        result.put("cpuRecord", cpu.summary());
        result.put("frameInterval", interval.summary());
        result.put("gpuPasses", gpuPasses);
        return result;
    }

    @Override public void close() {
        if (encoder == null) return;
        for (var pool : pools) pool.close();
        encoder = null;
    }
}
