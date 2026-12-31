package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.HistoryPolicy;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.ResourceSpec;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageBlit;

import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

final class ResidentColorHistory implements AutoCloseable {
    static final String TARGET = "colortex10";
    private static final long BUDGET = 128L << 20;
    private final GameFrameResources images;
    private final ResourceSpec spec;
    private boolean published;

    ResidentColorHistory(int width, int height) {
        spec = new ResourceSpec(TARGET, GpuFormat.RGBA16_FLOAT, width, height, 1, HistoryPolicy.HISTORY);
        images = new GameFrameResources(RenderSystem.getDevice(), List.of(spec),
                new GameFrameResources.Limits(8192, BUDGET / 2, 1, 1, BUDGET));
    }

    VulkanGpuTexture texture(boolean alternate) {
        if (!alternate && !published) throw new IllegalStateException("Resident history is not published");
        return image(alternate ? 1 : 0);
    }

    VulkanGpuTextureView view(boolean alternate) {
        texture(alternate);
        return (VulkanGpuTextureView) images.view(TARGET, alternate ? 1 : 0, 0);
    }

    private VulkanGpuTexture image(int side) {
        return (VulkanGpuTexture) images.texture(TARGET, side);
    }

    void recordReplayPublication(VkCommandBuffer commands) {
        if (published) throw new IllegalStateException("The feedback control records one publication");
        try (var stack = MemoryStack.stackPush()) {
            var properties = VkFormatProperties.calloc(stack);
            vkGetPhysicalDeviceFormatProperties(commands.getDevice().getPhysicalDevice(), VulkanConst.toVk(spec.format()), properties);
            int required = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT;
            if ((properties.optimalTilingFeatures() & required) != required)
                throw new IllegalStateException("Cannot publish the exact replay format on this device");
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            var regions = VkImageBlit.calloc(1, stack);
            var region = regions.get(0);
            region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.srcOffsets(1).set(spec.width(), spec.height(), 1);
            region.dstOffsets(0).set(0, spec.height(), 0);
            region.dstOffsets(1).set(spec.width(), 0, 1);
            vkCmdBlitImage(commands, image(1).vkImage(), VK_IMAGE_LAYOUT_GENERAL,
                    image(0).vkImage(), VK_IMAGE_LAYOUT_GENERAL, regions, VK_FILTER_NEAREST);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
        }
    }

    void confirmAppended() { published = true; }

    @Override public void close() { images.close(); }
}
