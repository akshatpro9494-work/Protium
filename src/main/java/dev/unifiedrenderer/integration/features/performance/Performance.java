package dev.unifiedrenderer.integration.features.performance;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.integration.PlayerNotice;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.hud.Panels;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Speed and sensors while playing. The render thread only notes when a frame came; everything else happens once a second on
 * another thread, which exists only while somebody wants to see it.
 */
public final class Performance implements Panels.Panel {
    private static final long SECOND = 1_000_000_000L;
    /** As Minecraft writes its coordinates. */
    private static final int TEXT = 0xFFE0E0E0, BEHIND = 0x90505050;

    private record State(FrameStats frames, Sensors.Reading sensors, int left) {}

    private static final FrameTimes times = new FrameTimes();
    private static volatile State state = new State(FrameStats.NONE, Sensors.Reading.NONE, 0);
    private static volatile Benchmark benchmark;
    private static Thread reader;
    /** Of the reading thread. Stays open, since Windows keeps what is asked for its counters. */
    private static Sensors sensors;

    private final List<String> rows = new ArrayList<>();
    private int width;
    private State drawn;
    private int seen = -1;

    /** At the start of every frame: later in it, work that takes longer in one frame than in the next would blur the lows. */
    public static void frame() {
        if (!Features.ACTIVE || !wanted()) return;
        if (Minecraft.getInstance().level == null) { times.pause(); return; }
        boolean reads = reader != null && reader.isAlive();
        if (!reads) times.pause();
        times.frame();
        if (reads) return;
        String card = RenderSystem.getDevice().getDeviceInfo().name();
        reader = Thread.ofPlatform().daemon().name("Protium sensors").priority(Thread.MIN_PRIORITY).start(() -> read(card));
    }

    private static boolean wanted() { return Setting.PERFORMANCE.on() || benchmark != null; }

    /** Counts from now; a running one starts again. */
    public static void measure() {
        benchmark = new Benchmark(Setting.PERFORMANCE_BENCHMARK.whole(), times.count(), Minecraft.getInstance());
    }

    private static void read(String card) {
        if (sensors == null) sensors = new Sensors(card);
        // Counters tell what was since the last question, which may be long ago.
        else sensors.read();
        long next = System.nanoTime() + SECOND;
        while (wanted()) {
            try { Thread.sleep(Math.max((next - System.nanoTime()) / 1_000_000, 1)); }
            catch (InterruptedException stop) { return; }
            next += SECOND;
            var reading = sensors.read();
            var running = benchmark;
            long now = System.nanoTime();
            state = new State(FrameStats.of(times.since(0, Setting.PERFORMANCE_TIME.whole() * SECOND)), reading, running == null ? 0 : running.left(now));
            if (running == null) continue;
            running.add(reading);
            if (now - running.begin < running.seconds * SECOND) continue;
            var mc = Minecraft.getInstance();
            String result = running.finish(FrameStats.of(times.since(running.firstFrame, now - running.begin)), now - running.begin);
            if (benchmark == running) benchmark = null;
            mc.execute(() -> PlayerNotice.show(result));
        }
    }

    @Override public Setting enabled() { return Setting.PERFORMANCE; }
    @Override public Setting place() { return Setting.PERFORMANCE_PLACE; }
    @Override public Setting scale() { return Setting.PERFORMANCE_SCALE; }
    @Override public int width() { return width; }
    @Override public int height() { return rows.size() * Minecraft.getInstance().font.lineHeight; }
    @Override public float size(Minecraft mc) { return Panels.debugSize(mc); }

    @Override public void draw(GuiGraphicsExtractor graphics) {
        var font = Minecraft.getInstance().font;
        boolean right = Panels.right(this);
        for (int i = 0; i < rows.size(); i++) {
            String row = rows.get(i);
            int wide = font.width(row), x = right ? width - 1 - wide : 1, y = 1 + i * font.lineHeight;
            graphics.fill(x - 1, y - 1, x + wide + 1, y + font.lineHeight - 1, BEHIND);
            graphics.text(font, row, x, y, TEXT, false);
        }
    }

    @Override public boolean prepare(Minecraft mc) {
        var now = state;
        if (now != drawn || seen != Settings.changes()) {
            drawn = now;
            seen = Settings.changes();
            fill(now);
        }
        return !rows.isEmpty();
    }

    private void fill(State now) {
        rows.clear();
        var frames = now.frames;
        var sensors = now.sensors;
        if (now.left > 0) rows.add("Benchmark: " + now.left + " s");
        if (Setting.PERFORMANCE_FPS.on()) row("FPS", "%.0f", frames.frames() == 0 ? Double.NaN : frames.average());
        if (Setting.PERFORMANCE_LOWS.on()) {
            row("1% low", "%.0f", frames.frames() == 0 ? Double.NaN : frames.low1());
            row("0.1% low", "%.0f", frames.frames() == 0 ? Double.NaN : frames.low01());
        }
        if (Setting.PERFORMANCE_CPU.on()) row("CPU", "%.0f %%", sensors.cpuPercent());
        if (Setting.PERFORMANCE_CPU_POWER.on()) row("CPU power", "%.0f W", sensors.cpuWatts());
        if (Setting.PERFORMANCE_GPU.on()) row("GPU", "%.0f %%", sensors.gpuPercent());
        if (Setting.PERFORMANCE_GPU_POWER.on()) row("GPU power", "%.0f W", sensors.gpuWatts());
        if (Setting.PERFORMANCE_GPU_HEAT.on()) row("GPU temp", "%.0f °C", sensors.gpuDegrees());
        if (Setting.PERFORMANCE_GPU_CLOCK.on()) row("GPU clock", "%.0f MHz", sensors.gpuMegahertz());
        if (Setting.PERFORMANCE_RAM.on()) memory("RAM", sensors.ram(), sensors.ramWhole());
        if (Setting.PERFORMANCE_VRAM.on()) memory("VRAM", sensors.vram(), sensors.vramWhole());
        var font = Minecraft.getInstance().font;
        width = 2 + rows.stream().mapToInt(font::width).max().orElse(0);
    }

    private void row(String name, String format, double value) {
        rows.add(name + ": " + (Double.isNaN(value) ? "unavailable" : String.format(Locale.ROOT, format, value)));
    }

    private void memory(String name, double used, double whole) {
        rows.add(name + ": " + (Double.isNaN(used) ? "unavailable" : String.format(Locale.ROOT, "%.1f / %.0f GB", used / (1 << 30), whole / (1 << 30))));
    }
}
