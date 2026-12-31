package dev.unifiedrenderer.integration;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineExecutableInfoKHR;
import org.lwjgl.vulkan.VkPipelineExecutablePropertiesKHR;
import org.lwjgl.vulkan.VkPipelineExecutableStatisticKHR;
import org.lwjgl.vulkan.VkPipelineInfoKHR;
import org.slf4j.LoggerFactory;

import static org.lwjgl.vulkan.KHRPipelineExecutableProperties.*;

/** What the driver says about the code it made of a program: size, registers, spilled memory. Only for measurements. */
final class PipelineStatistics {
    static final boolean ENABLED = Boolean.getBoolean("unifiedrenderer.pipelineStatistics");
    static final int CREATE_FLAGS = ENABLED ? VK_PIPELINE_CREATE_CAPTURE_STATISTICS_BIT_KHR : 0;

    private PipelineStatistics() {}

    static void log(VkDevice device, String name, long pipeline) {
        if (!ENABLED) return;
        try (var stack = MemoryStack.stackPush()) {
            var count = stack.mallocInt(1);
            var info = VkPipelineInfoKHR.calloc(stack).sType$Default().pipeline(pipeline);
            vkGetPipelineExecutablePropertiesKHR(device, info, count, null);
            var parts = VkPipelineExecutablePropertiesKHR.calloc(count.get(0));
            for (var part : parts) part.sType$Default();
            vkGetPipelineExecutablePropertiesKHR(device, info, count, parts);
            for (int i = 0; i < parts.capacity(); i++) {
                var which = VkPipelineExecutableInfoKHR.calloc(stack).sType$Default().pipeline(pipeline).executableIndex(i);
                vkGetPipelineExecutableStatisticsKHR(device, which, count, null);
                var values = VkPipelineExecutableStatisticKHR.calloc(count.get(0));
                for (var value : values) value.sType$Default();
                vkGetPipelineExecutableStatisticsKHR(device, which, count, values);
                var line = new StringBuilder("Pipeline statistics ").append(name).append(" | ").append(parts.get(i).nameString());
                for (var value : values) line.append(" | ").append(value.nameString()).append(' ')
                        .append(value.format() == VK_PIPELINE_EXECUTABLE_STATISTIC_FORMAT_FLOAT64_KHR ? value.value().f64() : value.value().u64());
                LoggerFactory.getLogger("protium").info(line.toString());
                values.free();
            }
            parts.free();
        }
    }
}
