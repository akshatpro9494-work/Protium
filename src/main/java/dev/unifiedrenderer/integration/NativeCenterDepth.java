package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkImageCopy;

import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/**
 * The depth in the middle of the screen, following it with a delay. A pack reads it as {@code centerDepthSmooth}. It stays
 * on the GPU: one texel, eased by a draw of one pixel per frame.
 */
final class NativeCenterDepth {
    private static final String EASE = """
            #version 450
            layout(binding = 0) uniform sampler2D scene;
            layout(binding = 1) uniform sampler2D last;
            layout(location = 0) flat in float value;
            layout(location = 0) out float eased;
            void main() {
                float now = 1.0 - texture(scene, vec2(0.5)).r;
                eased = value < 1.0 ? mix(texture(last, vec2(0.5)).r, now, value) : now;
            }
            """;

    private final VulkanCommandEncoder encoder = RendererDiagnostics.borrowedVulkanDevice().createCommandEncoder();
    private final VulkanGpuTextureView scene, eased = texel("Unified center depth"), next = texel("Unified next center depth");
    private final NativeImageDraw ease;
    private final double decay;
    private boolean started;

    /**
     * @param scene    the scene's depth
     * @param sampler  a sampler without filtering
     * @param halfLife the pack's {@code centerDepthHalflife}, in tenths of a second
     */
    NativeCenterDepth(VulkanGpuTextureView scene, long sampler, float halfLife) {
        this.scene = scene;
        decay = Math.log(2) / (halfLife * 0.1);
        ease = new NativeImageDraw("center-depth", EASE, 2, sampler, GpuFormat.R32_FLOAT);
    }

    private static VulkanGpuTextureView texel(String name) {
        var frontend = RenderSystem.getDevice();
        return (VulkanGpuTextureView) frontend.createTextureView(frontend.createTexture(name, GpuTexture.USAGE_RENDER_ATTACHMENT
                | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST, GpuFormat.R32_FLOAT, 1, 1, 1, 1));
    }

    /** Always the same image, so that the passes can bind it once. */
    VulkanGpuTextureView view() { return eased; }

    /** Follows the depth as it is now, or takes it over in the first frame. Call once per frame, before the hand is drawn. */
    void advance(float frameTime) {
        follow(started ? (float) -Math.expm1(-decay * frameTime) : 1);
        started = true;
    }

    private void follow(float share) {
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            ease.record(commands, stack, next, share, scene, eased);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            var region = VkImageCopy.calloc(1, stack);
            region.get(0).srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.get(0).dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.get(0).extent().set(1, 1, 1);
            vkCmdCopyImage(commands, ((VulkanGpuTexture) next.texture()).vkImage(), VK_IMAGE_LAYOUT_GENERAL,
                    ((VulkanGpuTexture) eased.texture()).vkImage(), VK_IMAGE_LAYOUT_GENERAL, region);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not follow the center depth");
            encoder.execute(commands);
        }
    }

    /** The game retires the images itself; {@link #destroy} follows once no submitted frame uses the draw. */
    void close() {
        for (var view : List.of(eased, next)) {
            var texture = view.texture();
            view.close();
            texture.close();
        }
    }

    void destroy() { ease.destroy(); }
}
