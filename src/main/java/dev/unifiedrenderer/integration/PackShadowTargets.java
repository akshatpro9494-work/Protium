package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.shader.runtime.PackShadowTargetPlan;
import org.joml.Vector4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkFormatProperties;
import org.lwjgl.vulkan.VkSamplerCreateInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import static dev.unifiedrenderer.shader.runtime.PackShadowTargetPlan.ALL_DEPTH;
import static dev.unifiedrenderer.shader.runtime.PackShadowTargetPlan.DEPTH_CLEAR;
import static dev.unifiedrenderer.shader.runtime.PackShadowTargetPlan.OPAQUE_DEPTH;
import static org.lwjgl.vulkan.VK10.*;

/** Owns the selected shadow attachments and sampled views on the game Vulkan device. */
final class PackShadowTargets implements AutoCloseable, Destroyable {
    private static final long IMAGE_BUDGET = 512L << 20;
    private final GpuDevice frontend = RenderSystem.getDevice();
    private final VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder nativeEncoder = backend.createCommandEncoder();
    private final PackShadowTargetPlan plan;
    private final GameFrameResources images;
    private final List<String> cleanupErrors = new ArrayList<>();
    private long colorSampler, compareSampler, texelFetchSampler;
    private boolean closed, samplersDestroyed;

    PackShadowTargets(PackShadowTargetPlan plan) {
        this.plan = plan;
        encoder();
        validateFormats();
        images = new GameFrameResources(frontend, plan.resources(), new GameFrameResources.Limits(
                8192, IMAGE_BUDGET, plan.resources().size(), 1, IMAGE_BUDGET));
        try {
            colorSampler = createSampler(VK_FILTER_LINEAR, false);
            compareSampler = createSampler(VK_FILTER_LINEAR, true);
            texelFetchSampler = createSampler(VK_FILTER_NEAREST, false);
            validateImages();
        } catch (RuntimeException | LinkageError | AssertionError failure) {
            try { close(); }
            catch (RuntimeException | LinkageError cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    private CommandEncoder encoder() {
        RenderSystem.assertOnRenderThread();
        require(!closed && RenderSystem.tryGetDevice() == frontend && RendererDiagnostics.borrowedVulkanDevice() == backend
                && Gpu.vulkan(frontend.createCommandEncoder()) == nativeEncoder && !Gpu.inPass(frontend.createCommandEncoder()), "Expected the live game Vulkan encoder outside a render pass");
        return frontend.createCommandEncoder();
    }

    void clearForFrame() {
        var encoder = encoder();
        encoder.clearDepthTexture(texture(ALL_DEPTH, 0), DEPTH_CLEAR);
        for (var color : plan.colors()) {
            var clear = color.clear();
            for (int side = 0; side < images.spec(color.id()).physicalSides(); side++)
                encoder.clearColorTexture(texture(color.id(), side), new Vector4f(clear.r(), clear.g(), clear.b(), clear.a()));
        }
    }

    /** Called after the opaque shadow pass, before translucent geometry updates the all-geometry depth. */
    void copyOpaqueDepth() {
        int size = plan.resolution();
        encoder().copyTextureToTexture(texture(ALL_DEPTH, 0), texture(OPAQUE_DEPTH, 0), 0, 0, 0, 0, 0, size, size);
    }

    GpuTexture texture(String id, int side) { return images.texture(id, side); }
    GpuTextureView view(String id, int side) { return images.view(id, side, 0); }
    long logicalBytes() { return images.activeLogicalBytes(); }

    enum SampleMode { COLOR, DEPTH_COMPARE, DEPTH_TEXEL_FETCH }

    SampledView sampled(String id, int side, SampleMode mode) {
        encoder();
        var view = (VulkanGpuTextureView) view(id, side);
        var spec = images.spec(id);
        require(spec.isDepth() == (mode != SampleMode.COLOR), "Shadow texture aspect differs from the requested sampling mode");
        boolean compare = mode == SampleMode.DEPTH_COMPARE;
        var metadata = new NativeGraphicsBindings.ImageMetadata(NativeGraphicsBindings.Dimension.D2, NativeGraphicsBindings.Scalar.FLOAT,
                spec.isDepth() ? "d32_sfloat" : "rgba8", spec.isDepth(), compare, spec.width(), spec.height(), 1, 1, 1);
        long sampler = switch (mode) {
            case COLOR -> colorSampler;
            case DEPTH_COMPARE -> compareSampler;
            case DEPTH_TEXEL_FETCH -> texelFetchSampler;
        };
        return new SampledView(view, sampler, metadata);
    }

    record SampledView(VulkanGpuTextureView view, long sampler, NativeGraphicsBindings.ImageMetadata metadata) {}

    private void validateFormats() {
        try (var stack = MemoryStack.stackPush()) {
            var features = VkFormatProperties.calloc(stack);
            int common = VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
                    | org.lwjgl.vulkan.VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT | org.lwjgl.vulkan.VK11.VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
            vkGetPhysicalDeviceFormatProperties(backend.vkDevice().getPhysicalDevice(), VK_FORMAT_D32_SFLOAT, features);
            int depth = common | VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT;
            require((features.optimalTilingFeatures() & depth) == depth, "D32_SFLOAT lacks a required depth attachment, transfer, or sampled image feature");
            vkGetPhysicalDeviceFormatProperties(backend.vkDevice().getPhysicalDevice(), VK_FORMAT_R8G8B8A8_UNORM, features);
            int color = common | VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT | VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BLEND_BIT
                    | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
            require((features.optimalTilingFeatures() & color) == color, "RGBA8_UNORM lacks a required shadow attachment, blending, transfer, or sample feature");
        }
    }

    private void validateImages() {
        var handles = new HashSet<Long>();
        for (var spec : plan.resources()) for (int side = 0; side < spec.physicalSides(); side++) {
            var texture = texture(spec.id(), side);
            var view = view(spec.id(), side);
            require(texture instanceof VulkanGpuTexture nativeTexture && view instanceof VulkanGpuTextureView nativeView
                    && handles.add(nativeTexture.vkImage()) && nativeView.vkImageView() != 0
                    && texture.getFormat() == spec.format() && texture.getMipLevels() == 1
                    && texture.getWidth(0) == spec.width() && texture.getHeight(0) == spec.height(),
                    "Shadow images must be distinct game Vulkan allocations with the observed extent and format");
        }
    }

    private long createSampler(int filter, boolean compare) {
        try (var stack = MemoryStack.stackPush()) {
            var info = VkSamplerCreateInfo.calloc(stack).sType$Default().minFilter(filter).magFilter(filter)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .minLod(0).maxLod(0).compareEnable(compare).compareOp(VK_COMPARE_OP_LESS_OR_EQUAL);
            var result = stack.mallocLong(1);
            int status = vkCreateSampler(backend.vkDevice(), info, null, result);
            require(status == VK_SUCCESS, "Could not create game Vulkan shadow sampler, VkResult=" + status);
            return result.get(0);
        }
    }

    @Override public void close() {
        if (closed) return;
        encoder();
        nativeEncoder.queueForDestroy(this);
        closed = true;
        images.close();
    }

    boolean samplersDestroyed() { return samplersDestroyed; }
    List<String> cleanupErrors() {
        var errors = new ArrayList<>(cleanupErrors);
        errors.addAll(images.closeFailures());
        return List.copyOf(errors);
    }

    @Override public void destroy() {
        require(closed, "Only the game retirement queue destroys the owned shadow samplers");
        if (samplersDestroyed) return;
        destroySampler(texelFetchSampler);
        destroySampler(compareSampler);
        destroySampler(colorSampler);
        samplersDestroyed = true;
    }

    private void destroySampler(long sampler) {
        if (sampler == 0) return;
        try { vkDestroySampler(backend.vkDevice(), sampler, null); }
        catch (RuntimeException | LinkageError failure) { cleanupErrors.add(failure.toString()); }
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }
}
