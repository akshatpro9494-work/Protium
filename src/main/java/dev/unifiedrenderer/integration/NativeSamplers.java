package dev.unifiedrenderer.integration;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.*;

/** The samplers of one owner, one object per state. The owner calls {@link #destroy} on the game's retirement queue. */
final class NativeSamplers {
    private record State(boolean linear, boolean linearMips, boolean repeat, int levels) {}

    private final VkDevice device;
    private final Map<State, Long> samplers = new HashMap<>();

    NativeSamplers(VkDevice device) { this.device = device; }

    /** @param levels mip levels the sampler may reach */
    long get(boolean linear, boolean linearMips, boolean repeat, int levels) {
        return samplers.computeIfAbsent(new State(linear, linearMips, repeat, levels), this::create);
    }

    private long create(State state) {
        try (var stack = MemoryStack.stackPush()) {
            int filter = state.linear() ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
            int wrap = state.repeat() ? VK_SAMPLER_ADDRESS_MODE_REPEAT : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
            var info = VkSamplerCreateInfo.calloc(stack).sType$Default().minFilter(filter).magFilter(filter)
                    .mipmapMode(state.linearMips() ? VK_SAMPLER_MIPMAP_MODE_LINEAR : VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(wrap).addressModeV(wrap).addressModeW(wrap).maxLod(state.levels() - 1f);
            var handle = stack.mallocLong(1);
            if (vkCreateSampler(device, info, null, handle) != VK_SUCCESS) throw new IllegalStateException("Could not create a sampler for " + state);
            return handle.get(0);
        }
    }

    void destroy() {
        samplers.values().forEach(sampler -> vkDestroySampler(device, sampler, null));
        samplers.clear();
    }
}
