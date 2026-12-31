package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkImageBlit;
import org.lwjgl.vulkan.VkImageMemoryBarrier;

import static org.lwjgl.vulkan.VK10.*;

final class NativeColorMips {
    private NativeColorMips() {}

    static void record(VkCommandBuffer commands, VulkanGpuTexture texture, NativeOddColorMips oddKernel) {
        int usage = GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST;
        int levels = texture.getMipLevels();
        if (levels < 2 || (texture.usage() & usage) != usage || texture.getDepthOrLayers() != 1
                || !texture.getFormat().hasColorAspect()) {
            throw new IllegalArgumentException("Mip generation needs a transferable 2D color mip chain");
        }
        try (var stack = MemoryStack.stackPush()) {
            var properties = VkFormatProperties.calloc(stack);
            vkGetPhysicalDeviceFormatProperties(commands.getDevice().getPhysicalDevice(),
                    VulkanConst.toVk(texture.getFormat()), properties);
            int features = VK_FORMAT_FEATURE_BLIT_SRC_BIT | VK_FORMAT_FEATURE_BLIT_DST_BIT
                    | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
            if ((properties.optimalTilingFeatures() & features) != features)
                throw new UnsupportedOperationException("Exact color format cannot be linearly blitted: " + texture.getFormat());
            int stages = VK_PIPELINE_STAGE_TRANSFER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            int reads = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_SHADER_READ_BIT;
            int writes = VK_ACCESS_TRANSFER_WRITE_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;
            imageBarrier(commands, stack, texture, levels, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT, stages, reads | writes);
            var blits = VkImageBlit.calloc(1, stack);
            var blit = blits.get(0);
            blit.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            blit.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            var mipBarrier = barrier(stack, texture, 1, writes, reads);
            for (int mip = 1; mip < levels; mip++) {
                blit.srcSubresource().mipLevel(mip - 1);
                blit.dstSubresource().mipLevel(mip);
                blit.srcOffsets(1).set(extent(texture.getWidth(0), mip - 1), extent(texture.getHeight(0), mip - 1), 1);
                blit.dstOffsets(1).set(extent(texture.getWidth(0), mip), extent(texture.getHeight(0), mip), 1);
                int sourceWidth = extent(texture.getWidth(0), mip - 1), sourceHeight = extent(texture.getHeight(0), mip - 1);
                if (oddKernel != null && needsOddFilter(sourceWidth, sourceHeight)) {
                    try (var levelStack = MemoryStack.stackPush()) {
                        oddKernel.draw(commands, levelStack, mip, extent(sourceWidth, 1), extent(sourceHeight, 1));
                    }
                } else {
                    vkCmdBlitImage(commands, texture.vkImage(), VK_IMAGE_LAYOUT_GENERAL, texture.vkImage(),
                            VK_IMAGE_LAYOUT_GENERAL, blits, VK_FILTER_LINEAR);
                }
                if (mip + 1 < levels) {
                    mipBarrier.get(0).subresourceRange().baseMipLevel(mip);
                    vkCmdPipelineBarrier(commands, stages, stages,
                            0, null, null, mipBarrier);
                }
            }
            imageBarrier(commands, stack, texture, levels, stages,
                    writes, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        }
    }

    static int extent(int base, int mip) { return Math.max(1, base >> mip); }

    static boolean needsOddFilter(int width, int height) {
        return width > 1 && (width & 1) != 0 || height > 1 && (height & 1) != 0;
    }

    private static void imageBarrier(VkCommandBuffer command, MemoryStack stack, VulkanGpuTexture texture,
                                     int levels, int sourceStage, int sourceAccess, int destStage, int destAccess) {
        vkCmdPipelineBarrier(command, sourceStage, destStage, 0, null, null,
                barrier(stack, texture, levels, sourceAccess, destAccess));
    }

    private static VkImageMemoryBarrier.Buffer barrier(MemoryStack stack, VulkanGpuTexture texture,
                                                       int levels, int sourceAccess, int destAccess) {
        var barriers = VkImageMemoryBarrier.calloc(1, stack);
        barriers.get(0).sType$Default().image(texture.vkImage())
                .oldLayout(VK_IMAGE_LAYOUT_GENERAL).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                .srcAccessMask(sourceAccess).dstAccessMask(destAccess)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(levels).layerCount(1);
        return barriers;
    }
}
