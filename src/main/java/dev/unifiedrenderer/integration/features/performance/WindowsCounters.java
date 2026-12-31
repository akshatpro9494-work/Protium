package dev.unifiedrenderer.integration.features.performance;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

/** The counters that Windows' own Task Manager and Performance Monitor read. */
final class WindowsCounters {
    private static final int AS_DOUBLE = 0x200, ABOVE_HUNDRED = 0x8000, MEMORY_STATUS = 64;
    private final Arena arena = Arena.ofAuto();
    private final MemorySegment query, answer = arena.allocate(MEMORY_STATUS, 8), type = arena.allocate(8, 8), processor, energy;
    private final MethodHandle collect, value, memory;

    WindowsCounters() throws Throwable {
        var library = new Native("pdh");
        if ((int) library.call("PdhOpenQueryW", ADDRESS, JAVA_LONG, ADDRESS).invokeExact(MemorySegment.NULL, 0L, answer) != 0) throw new IllegalStateException("No counters");
        query = answer.get(ADDRESS, 0);
        var add = library.call("PdhAddEnglishCounterW", ADDRESS, ADDRESS, JAVA_LONG, ADDRESS);
        processor = counter(add, "\\Processor Information(_Total)\\% Processor Utility");
        energy = counter(add, "\\Energy Meter(RAPL_Package0_PKG)\\Power");
        collect = library.call("PdhCollectQueryData", ADDRESS);
        value = library.call("PdhGetFormattedCounterValue", ADDRESS, JAVA_INT, ADDRESS, ADDRESS);
        memory = new Native("kernel32").call("GlobalMemoryStatusEx", ADDRESS);
        next();
    }

    private MemorySegment counter(MethodHandle add, String path) throws Throwable {
        return (int) add.invokeExact(query, arena.allocateFrom(path, StandardCharsets.UTF_16LE), 0L, answer) == 0 ? answer.get(ADDRESS, 0) : null;
    }

    /** The counters tell what was between two calls of this. */
    void next() throws Throwable { int ignored = (int) collect.invokeExact(query); }

    private double read(MemorySegment counter) throws Throwable {
        if (counter == null || (int) value.invokeExact(counter, AS_DOUBLE | ABOVE_HUNDRED, type, answer) != 0 || Integer.compareUnsigned(answer.get(JAVA_INT, 0), 1) > 0) return Double.NaN;
        return answer.get(JAVA_DOUBLE, 8);
    }

    /** As Task Manager: never above 100. */
    double percent() throws Throwable { return Math.min(read(processor), 100); }
    double watts() throws Throwable { return read(energy) / 1000; }

    /** Used and whole memory of the computer in bytes. */
    double[] memory() throws Throwable {
        answer.set(JAVA_INT, 0, MEMORY_STATUS);
        if ((int) memory.invokeExact(answer) == 0) return new double[]{Double.NaN, Double.NaN};
        double whole = answer.get(JAVA_LONG, 8);
        return new double[]{whole - answer.get(JAVA_LONG, 16), whole};
    }
}
