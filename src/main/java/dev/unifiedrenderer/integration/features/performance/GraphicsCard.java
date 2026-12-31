package dev.unifiedrenderer.integration.features.performance;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.util.Locale;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** What NVIDIA's driver tells about the card, through the library that comes with it. */
final class GraphicsCard {
    private static final int MEMORY_SIZE = 40, NAME_SIZE = 96, CORE_CLOCK = 0;
    private final MemorySegment device, answer;
    private final MethodHandle power, use, memory, temperature, clock;

    /** @param name the card that the game uses, since a computer can have several */
    GraphicsCard(String name) throws Throwable {
        boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
        var library = new Native(windows ? "nvml" : "libnvidia-ml.so.1");
        var arena = Arena.ofAuto();
        answer = arena.allocate(NAME_SIZE, 8);
        check((int) library.call("nvmlInit_v2").invokeExact());
        check((int) library.call("nvmlDeviceGetCount_v2", ADDRESS).invokeExact(answer));
        int count = answer.get(JAVA_INT, 0);
        var byIndex = library.call("nvmlDeviceGetHandleByIndex_v2", JAVA_INT, ADDRESS);
        var named = library.call("nvmlDeviceGetName", ADDRESS, ADDRESS, JAVA_INT);
        MemorySegment found = null;
        for (int i = 0; i < count; i++) {
            check((int) byIndex.invokeExact(i, answer));
            var each = answer.get(ADDRESS, 0);
            if (found == null) found = each;
            check((int) named.invokeExact(each, answer, NAME_SIZE));
            if (name.contains(answer.getString(0))) { found = each; break; }
        }
        if (found == null) throw new IllegalStateException("No card");
        device = found;
        power = library.call("nvmlDeviceGetPowerUsage", ADDRESS, ADDRESS);
        use = library.call("nvmlDeviceGetUtilizationRates", ADDRESS, ADDRESS);
        memory = library.call("nvmlDeviceGetMemoryInfo_v2", ADDRESS, ADDRESS);
        temperature = library.call("nvmlDeviceGetTemperature", ADDRESS, JAVA_INT, ADDRESS);
        clock = library.call("nvmlDeviceGetClockInfo", ADDRESS, JAVA_INT, ADDRESS);
    }

    private static void check(int result) { if (result != 0) throw new IllegalStateException("NVML says " + result); }

    double watts() throws Throwable { return (int) power.invokeExact(device, answer) == 0 ? answer.get(JAVA_INT, 0) / 1000. : Double.NaN; }
    double percent() throws Throwable { return (int) use.invokeExact(device, answer) == 0 ? answer.get(JAVA_INT, 0) : Double.NaN; }
    double degrees() throws Throwable { return (int) temperature.invokeExact(device, 0, answer) == 0 ? answer.get(JAVA_INT, 0) : Double.NaN; }
    double megahertz() throws Throwable { return (int) clock.invokeExact(device, CORE_CLOCK, answer) == 0 ? answer.get(JAVA_INT, 0) : Double.NaN; }

    /** Used and whole video memory in bytes. */
    double[] memory() throws Throwable {
        answer.set(JAVA_INT, 0, MEMORY_SIZE | 2 << 24);
        return (int) memory.invokeExact(device, answer) == 0 ? new double[]{answer.get(JAVA_LONG, 32), answer.get(JAVA_LONG, 8)} : new double[]{Double.NaN, Double.NaN};
    }
}
