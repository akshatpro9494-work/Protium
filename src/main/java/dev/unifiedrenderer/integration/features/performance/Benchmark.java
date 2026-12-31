package dev.unifiedrenderer.integration.features.performance;

import dev.unifiedrenderer.settings.Places;
import dev.unifiedrenderer.integration.ShaderPacks;
import dev.unifiedrenderer.integration.features.Features;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

/** One measurement over a fixed time, which ends as a text file. */
public final class Benchmark {
    public static final String FOLDER = "-benchmarks";
    final int seconds, firstFrame;
    final long begin = System.nanoTime();
    private final List<Sensors.Reading> readings = new ArrayList<>();
    private final String conditions;

    Benchmark(int seconds, int firstFrame, Minecraft mc) {
        this.seconds = seconds;
        this.firstFrame = firstFrame;
        var window = mc.getWindow();
        conditions = String.format(Locale.ROOT, "Picture: %d x %d%nRender distance: %d chunks%nShaders: %s%n", window.getWidth(), window.getHeight(), mc.options.getEffectiveRenderDistance(),
                Features.packDraws() ? ShaderPacks.chosen().map(pack -> pack.getFileName().toString()).orElse("on") : "off");
    }

    int left(long now) { return (int) Math.max(seconds - (now - begin) / 1_000_000_000L, 0); }
    void add(Sensors.Reading reading) { readings.add(reading); }

    /** Writes the file and returns one line for the player. */
    String finish(FrameStats stats, long nanos) {
        var time = LocalDateTime.now();
        var text = new StringBuilder("Protium benchmark, " + time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + "\n\n").append(conditions)
                .append(String.format(Locale.ROOT, "Time: %.1f s, %d frames%n%nFPS: %.1f%n1%% low: %.1f%n0.1%% low: %.1f%n%n", nanos / 1e9, stats.frames(), stats.average(), stats.low1(), stats.low01()));
        line(text, "CPU use", "%.0f %%", 1, Sensors.Reading::cpuPercent);
        line(text, "CPU power", "%.1f W", 1, Sensors.Reading::cpuWatts);
        line(text, "GPU use", "%.0f %%", 1, Sensors.Reading::gpuPercent);
        line(text, "GPU power", "%.1f W", 1, Sensors.Reading::gpuWatts);
        line(text, "GPU temperature", "%.0f °C", 1, Sensors.Reading::gpuDegrees);
        line(text, "GPU clock", "%.0f MHz", 1, Sensors.Reading::gpuMegahertz);
        line(text, "RAM in use", "%.1f GB", 1 << 30, Sensors.Reading::ram);
        line(text, "Video memory in use", "%.1f GB", 1 << 30, Sensors.Reading::vram);
        text.append("\nEach low is the average of the slowest 1 % or 0.1 % of the frames. The other values are averages over the time; the highest stands in brackets.\n");
        String shown = String.format(Locale.ROOT, "%.0f FPS, 1%% low %.0f, 0.1%% low %.0f", stats.average(), stats.low1(), stats.low01());
        try {
            var folder = Files.createDirectories(Places.folder(FOLDER));
            Files.writeString(folder.resolve(time.format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH.mm.ss")) + ".txt"), text.toString().replace("\r\n", "\n"));
            return shown;
        } catch (IOException failure) {
            org.slf4j.LoggerFactory.getLogger("protium").warn("The benchmark cannot be saved", failure);
            return shown + ". The file could not be written.";
        }
    }

    private void line(StringBuilder text, String name, String format, double unit, ToDoubleFunction<Sensors.Reading> value) {
        var values = readings.stream().mapToDouble(value).filter(each -> !Double.isNaN(each)).summaryStatistics();
        text.append(name).append(": ").append(values.getCount() == 0 ? "unavailable" : String.format(Locale.ROOT, format + " (" + format + ")", values.getAverage() / unit, values.getMax() / unit)).append('\n');
    }
}
