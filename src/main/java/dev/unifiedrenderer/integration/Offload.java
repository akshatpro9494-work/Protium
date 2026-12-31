package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.sun.management.OperatingSystemMXBean;

import java.lang.management.ManagementFactory;

/**
 * The computer's memory as the place for what the graphics card has no room for. The GPU can read it there, over PCIe and
 * many times slower. Used only when the card is full, and never down to the last free memory: Windows then stops
 * single frames for up to 160 ms.
 */
final class Offload {
    static final boolean ENABLED = RenderMode.CURRENT == RenderMode.PLAY && dev.unifiedrenderer.settings.Setting.OFFLOAD.on();
    /**
     * Makes a buffer outside the memory of the card. The hint alone does not: the allocator puts what the CPU never maps on
     * the card. Nothing maps these buffers.
     */
    static final int USAGE = GpuBuffer.USAGE_HINT_CLIENT_STORAGE | GpuBuffer.USAGE_MAP_WRITE;
    private static final long KEEP_FREE = 1024L << 20;
    /** For what is drawn, without which the shaders would go: half of that. */
    private static final long KEEP_FREE_DRAWN = KEEP_FREE / 2;
    /** Lets a test meet a computer with less memory. */
    private static final long LIMIT = Long.getLong("unifiedrenderer.offloadLimitBytes", Long.MAX_VALUE);
    private static final OperatingSystemMXBean COMPUTER = ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    /** Lets a test meet a computer that is full, or nearly. */
    private static boolean full, nearlyFull;

    private Offload() {}

    /** Test only. */
    static void full(boolean now) { full = now; }
    /** Test only. */
    static void nearlyFull(boolean now) { nearlyFull = now; }

    /** Asked before each buffer, not in every frame. */
    static boolean fits(long bytes, boolean drawn) {
        return ENABLED && !full && bytes <= LIMIT - HostPage.held() && COMPUTER.getFreeMemorySize() - bytes >= (drawn ? KEEP_FREE_DRAWN : KEEP_FREE);
    }

    /** Whether storage should take what is not needed soon. */
    static boolean tight() { return nearlyFull || !fits(2 * VideoMemory.PAGE_BYTES, true); }

    static boolean holds(GpuBuffer buffer) { return (buffer.usage() & USAGE) == USAGE; }
}
