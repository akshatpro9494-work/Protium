package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.profiling.FrameTimeline;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import static org.lwjgl.vulkan.VK10.*;

/**
 * What the GPU did for one kind of draw: corners and pixels it ran a shader for. Only with {@code unifiedrenderer.passTimings}.
 * Results are read several frames later, so the game never waits for them.
 */
final class DrawStatistics {
    /** More than the two frames the game keeps in flight. */
    private static final int SLOTS = 4;
    private static final String[] COUNTS = {"vertices", "faces", "pixels"};

    private final VkDevice device;
    private final long pool;
    private final int draws;
    private final int[] rows = new int[SLOTS * 8];
    private final String[] names = new String[SLOTS * 8];
    private int next;

    /** @param draws of one frame */
    DrawStatistics(VkDevice device, int draws) {
        this.device = device;
        this.draws = draws;
        try (var stack = MemoryStack.stackPush()) {
            var handle = stack.mallocLong(1);
            int result = vkCreateQueryPool(device, VkQueryPoolCreateInfo.calloc(stack).sType$Default().queryType(VK_QUERY_TYPE_PIPELINE_STATISTICS)
                    .queryCount(SLOTS * draws).pipelineStatistics(VK_QUERY_PIPELINE_STATISTIC_VERTEX_SHADER_INVOCATIONS_BIT
                            | VK_QUERY_PIPELINE_STATISTIC_CLIPPING_PRIMITIVES_BIT | VK_QUERY_PIPELINE_STATISTIC_FRAGMENT_SHADER_INVOCATIONS_BIT), null, handle);
            if (result != VK_SUCCESS) throw new IllegalStateException("Could not create draw statistics: " + result);
            pool = handle.get(0);
        }
    }

    /** Outside of rendering, before {@link #begin}. */
    void prepare(VkCommandBuffer commands, String name) {
        if (names[next] != null) try (var stack = MemoryStack.stackPush()) {
            var values = stack.mallocLong(COUNTS.length);
            if (vkGetQueryPoolResults(device, pool, next, 1, values, COUNTS.length * Long.BYTES, VK_QUERY_RESULT_64_BIT) == VK_SUCCESS)
                for (int i = 0; i < COUNTS.length; i++) FrameTimeline.add(rows[next], names[next] + ' ' + COUNTS[i], values.get(i));
        }
        names[next] = name;
        rows[next] = FrameTimeline.row();
        vkCmdResetQueryPool(commands, pool, next, 1);
    }

    void begin(VkCommandBuffer commands) { vkCmdBeginQuery(commands, pool, next, 0); }

    void end(VkCommandBuffer commands) {
        vkCmdEndQuery(commands, pool, next);
        next = (next + 1) % (SLOTS * draws);
    }

    void destroy() { vkDestroyQueryPool(device, pool, null); }
}
