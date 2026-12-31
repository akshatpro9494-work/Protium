package dev.unifiedrenderer.integration;

import com.sun.management.GarbageCollectionNotificationInfo;
import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.OperatingSystemMXBean;
import com.sun.management.VMOption;
import org.slf4j.LoggerFactory;

import java.lang.management.ManagementFactory;
import javax.management.NotificationEmitter;
import javax.management.openmbean.CompositeData;

/**
 * Keeps memory free for the rest of the computer. The collector of the launcher, ZGC, fills the heap to its limit before it
 * cleans up, 7.7 of 8 GB for 1.2 GB in use. With 16 GB of memory Windows then has nothing left, and single frames wait for
 * it. The target only makes the collector start earlier; the game may still use the whole heap.
 */
final class HeapTarget {
    private static final String OPTION = "SoftMaxHeapSize";
    private static final long STEP = 256L << 20;

    private final HotSpotDiagnosticMXBean machine;
    private final long physical, limit;
    private long target;

    private HeapTarget(HotSpotDiagnosticMXBean machine, long physical, long limit) {
        this.machine = machine;
        this.physical = physical;
        this.limit = limit;
    }

    /** Does nothing for other collectors, or where the player chose a target. */
    static void install() {
        if (!RenderMode.CURRENT.rendersNatively() || !dev.unifiedrenderer.settings.Setting.HEAP_TARGET.on()) return;
        try {
            var machine = ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class);
            if (!Boolean.parseBoolean(machine.getVMOption("UseZGC").getValue())) return;
            var origin = machine.getVMOption(OPTION).getOrigin();
            if (origin != VMOption.Origin.DEFAULT && origin != VMOption.Origin.ERGONOMIC) return;
            var heap = new HeapTarget(machine, ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class).getTotalMemorySize(), Runtime.getRuntime().maxMemory());
            heap.apply(0);
            // The collector reports its pauses too, before anything is free again.
            for (var collector : ManagementFactory.getGarbageCollectorMXBeans())
                if (collector.getName().endsWith("Cycles") && collector instanceof NotificationEmitter emitter) emitter.addNotificationListener((notice, unused) -> {
                    if (!notice.getType().equals(GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION)) return;
                    var info = GarbageCollectionNotificationInfo.from((CompositeData) notice.getUserData()).getGcInfo();
                    long used = 0;
                    for (var pool : info.getMemoryUsageAfterGc().entrySet()) if (pool.getKey().startsWith("ZGC")) used += pool.getValue().getUsed();
                    heap.apply(used);
                }, null, null);
        } catch (RuntimeException | LinkageError unavailable) {
            LoggerFactory.getLogger("protium").info("The heap keeps its own target: {}", unavailable.toString());
        }
    }

    private synchronized void apply(long used) {
        long wanted = target(used, physical, limit);
        if (wanted == target) return;
        machine.setVMOption(OPTION, Long.toString(wanted));
        target = wanted;
        LoggerFactory.getLogger("protium").info("Heap target {} of {} MB, {} MB in use", wanted >> 20, limit >> 20, used >> 20);
    }

    /** A quarter of the computer's memory, but room for twice what is in use, so that the collector does not run all the time. */
    static long target(long used, long physical, long limit) {
        long wanted = Math.max(physical / 4, used * 2);
        return Math.min(limit, (wanted + STEP - 1) / STEP * STEP);
    }
}
