package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.platform.GpuMemoryBudget;
import dev.unifiedrenderer.platform.VulkanDiagnostics;

/**
 * Whether something large still fits on the graphics card. The driver tells how much this process may use, which follows
 * what other programs take. Asked before an allocation that can be left out, never in every frame.
 */
final class VideoMemory {
    /** Stays free for what the game and the driver allocate on their own. */
    private static final long MARGIN = 256L << 20;
    /** Terrain grows by this much at a time. */
    static final long PAGE_BYTES = 64L << 20;
    private static final long BLOCK_SLACK = 64L << 20;
    /** What the renderer itself usually takes; measured with the user's options at 2560x1440. */
    static final long RENDERER_BYTES = 1792L << 20;
    private static Boolean known;
    /** Lets a test meet a small card. */
    private static long limit = Long.getLong("unifiedrenderer.videoMemoryLimitBytes", Long.MAX_VALUE);

    private VideoMemory() {}

    /** Test only: from now on the card looks full once this process uses {@code bytes}. */
    static void limit(long bytes) { limit = bytes; }

    /** False when the driver does not tell; callers then need a bound of their own. */
    static boolean known() {
        if (!RendererDiagnostics.vulkan()) return false;
        if (known == null) known = VulkanDiagnostics.supports(RendererDiagnostics.borrowedVulkanDevice().vkDevice().getPhysicalDevice(), "VK_EXT_memory_budget");
        return known;
    }

    /** Used and usable bytes. */
    static GpuMemoryBudget read() {
        RenderSystem.assertOnRenderThread();
        var budget = GpuMemoryBudget.read(RendererDiagnostics.borrowedVulkanDevice().vkDevice().getPhysicalDevice());
        return new GpuMemoryBudget(budget.usedBytes(), Math.min(budget.budgetBytes(), limit));
    }

    /** What this process could still store before something has to leave the card. */
    static long room() {
        var now = read();
        return now.budgetBytes() - MARGIN - now.usedBytes() + idle();
    }

    /** For a message about what did not fit. */
    static String describe() {
        var now = read();
        return (now.usedBytes() >> 20) + " of " + (now.budgetBytes() >> 20) + " MB";
    }

    static boolean fits(long bytes) {
        if (!known()) return true;
        var now = read();
        long free = now.budgetBytes() - MARGIN - now.usedBytes();
        // What was given back often stays in a block of the allocator, and something as large fits there again.
        return bytes <= free || free > -MARGIN && bytes + BLOCK_SLACK <= idle();
    }

    /** Whether the next page of terrain would find no room. */
    static boolean crowded() { return !fits(PAGE_BYTES); }

    /** Bytes that should leave the card, because another program needs them or a limit was lowered. 0 while there is some room. */
    static long excess() {
        if (!known()) return 0;
        var now = read();
        long excess = now.usedBytes() - (now.budgetBytes() - MARGIN / 4);
        return excess <= 0 ? 0 : Math.max(0, excess - idle());
    }

    private static long idle() {
        var device = RendererDiagnostics.borrowedVulkanDevice();
        return GpuMemoryBudget.idle(device.vkDevice().getPhysicalDevice(), device.vma());
    }
}
