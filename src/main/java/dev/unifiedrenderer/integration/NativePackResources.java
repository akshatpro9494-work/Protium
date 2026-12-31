package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Textures;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Source;
import dev.unifiedrenderer.shader.runtime.PackShadowRasterProgram;
import net.minecraft.resources.Identifier;
import org.lwjgl.vulkan.VkDevice;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.lwjgl.vulkan.VK10.*;

/**
 * What pack programs bind besides the images of the window: the pack's own pictures, its custom images and buffers, and
 * the shadow maps. Owns the pictures and samplers; the storage and the shadow maps belong to the shadow pass.
 */
final class NativePackResources implements AutoCloseable {
    private record Picture(VulkanGpuTextureView view, long sampler) {}

    private final VkDevice device = RendererDiagnostics.borrowedVulkanDevice().vkDevice();
    private final NativeSamplers samplers = new NativeSamplers(device);
    private final List<AutoCloseable> owned = new ArrayList<>();
    private final Map<String, Picture> pictures = new HashMap<>();
    private final Map<String, String> storageSamplers = new TreeMap<>();
    private final Map<String, String> textures;
    private final PackStorageResources storage;
    private final PackShadowTargets shadow;

    /** @param storage null when the pack declares none */
    NativePackResources(PackShadowRasterProgram.Compiled program, PackPictures pack, PackStorageResources storage, PackShadowTargets shadow) throws IOException {
        this.storage = storage;
        this.shadow = shadow;
        textures = program.textures();
        program.storage().images().forEach((name, image) -> image.samplerName().ifPresent(sampler -> storageSamplers.put(sampler, name)));
        try {
            if (!program.shaderTreeSha256().equals(pack.contentHash())) throw new IOException("The pack's pictures and programs come from different versions");
            pack.pictures().forEach((path, picture) -> pictures.put(path, load(path, picture)));
        } catch (IOException | RuntimeException failure) {
            try { close(); destroy(); }
            catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

    Map<String, String> textures() { return textures; }
    /** The custom images by the sampler that reads them. */
    Map<String, String> storageSamplers() { return storageSamplers; }

    private Picture load(String path, PackPictures.Picture picture) {
        var frontend = RenderSystem.getDevice();
        var texture = frontend.createTexture("Unified pack picture " + path, GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST
                | GpuTexture.USAGE_COPY_SRC, GpuFormat.RGBA8_UNORM, picture.width(), picture.height(), 1, 1);
        owned.add(texture);
        var view = (VulkanGpuTextureView) frontend.createTextureView(texture);
        owned.add(view);
        var pixels = MemoryUtil.memAlloc(picture.pixels().length * Integer.BYTES);
        try {
            pixels.asIntBuffer().put(picture.pixels());
            frontend.createCommandEncoder().writeToTexture(texture, pixels, 0, 0, 0, 0, picture.width(), picture.height());
        } finally { MemoryUtil.memFree(pixels); }
        return new Picture(view, samplers.get(picture.blur(), false, !picture.clamp(), 1));
    }

    NativeGraphicsDescriptors.ImageResource noise() { return picture(textures.get("texture.noise")); }

    private NativeGraphicsDescriptors.ImageResource picture(String path) {
        var picture = pictures.get(path);
        if (picture != null) return image(device, picture.view(), picture.sampler(), false);
        if (path == null || path.indexOf(':') < 0) throw new IllegalStateException("The pack has no picture " + path);
        // The game may replace its own textures at any reload, after which this renderer starts anew.
        var view = (VulkanGpuTextureView) Textures.view(Identifier.parse(path));
        return image(device, view, samplers.get(false, true, true, view.mipLevels()), false);
    }

    /** Any source but the images of the window. */
    NativeGraphicsDescriptors.ImageResource sampled(Source source, NativeGraphicsBindings.Descriptor descriptor) {
        return switch (source) {
            case Source.Image picture -> picture(picture.path());
            case Source.Storage custom -> storage(custom.image(), true);
            case Source.ShadowDepth depth -> shadow("shadowtex" + depth.index(), descriptor.glslType().endsWith("Shadow")
                    ? PackShadowTargets.SampleMode.DEPTH_COMPARE : PackShadowTargets.SampleMode.DEPTH_TEXEL_FETCH);
            case Source.ShadowColor color -> shadow("shadowcolor" + color.index(), PackShadowTargets.SampleMode.COLOR);
            case Source.LightTable ignored -> image(device, (VulkanGpuTextureView) net.minecraft.client.Minecraft.getInstance().gameRenderer.lightmap(),
                    samplers.get(true, false, false, 1), false);
            case Source.Target target -> throw new IllegalStateException("No color target exists for " + descriptor.name());
            case Source.CenterDepth center -> throw new IllegalStateException("No scene depth exists for " + descriptor.name());
            case Source.SceneDepth depth -> throw new IllegalStateException("No scene depth exists for " + descriptor.name());
        };
    }

    private NativeGraphicsDescriptors.ImageResource shadow(String name, PackShadowTargets.SampleMode mode) {
        var sampled = shadow.sampled(name, 0, mode);
        return new NativeGraphicsDescriptors.ImageResource(device, sampled.view().vkImageView(), sampled.sampler(), VK_IMAGE_LAYOUT_GENERAL,
                sampled.metadata(), sampled.view());
    }

    /** A custom image or buffer that a program reads or writes directly. */
    NativeGraphicsDescriptors.Resource storage(NativeGraphicsBindings.Descriptor descriptor, LegacyShaderTranslator.Contract contract) {
        if (descriptor.kind() == NativeGraphicsBindings.Kind.STORAGE_IMAGE) return storage(descriptor.name(), false);
        int binding = contract.storageResources().stream().map(LegacyShaderTranslator.StageStorageResource::resource)
                .filter(resource -> resource.name().equals(descriptor.name())).findFirst().orElseThrow().logicalBinding();
        var range = storage.bufferDescriptor(binding);
        return new NativeGraphicsDescriptors.BufferResource(device, range.buffer(), range.range(), 0, range.range(), 1, storage.buffersByBinding().get(binding));
    }

    private NativeGraphicsDescriptors.ImageResource storage(String name, boolean sampled) {
        var image = storage.imagesByName().get(name);
        if (image == null) throw new IllegalStateException("The pack declares no image " + name);
        var spec = image.spec();
        var scalar = spec.format().scalar;
        var metadata = new NativeGraphicsBindings.ImageMetadata(spec.threeDimensional() ? NativeGraphicsBindings.Dimension.D3
                : NativeGraphicsBindings.Dimension.D2, scalar, spec.format().glsl, false, false, spec.width(), spec.height(), spec.depth(), 1, 1);
        long sampler = sampled ? samplers.get(scalar == NativeGraphicsBindings.Scalar.FLOAT, false, false, 1) : 0;
        return new NativeGraphicsDescriptors.ImageResource(device, image.view(), sampler, VK_IMAGE_LAYOUT_GENERAL, metadata, image);
    }

    /** Another view of the same levels, with its channels taken from elsewhere. The caller destroys it. */
    static long rearranged(VkDevice device, VulkanGpuTextureView view, int red, int green, int blue, int alpha) {
        try (var stack = MemoryStack.stackPush()) {
            var create = VkImageViewCreateInfo.calloc(stack).sType$Default().image(view.texture().vkImage())
                    .viewType(VK_IMAGE_VIEW_TYPE_2D).format(VulkanConst.toVk(view.texture().getFormat()));
            create.components().set(red, green, blue, alpha);
            create.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(view.baseMipLevel()).levelCount(view.mipLevels()).layerCount(1);
            var handle = stack.mallocLong(1);
            if (vkCreateImageView(device, create, null, handle) != VK_SUCCESS) throw new IllegalStateException("Could not view " + view.texture().getLabel());
            return handle.get(0);
        }
    }

    static NativeGraphicsDescriptors.ImageResource image(VkDevice device, VulkanGpuTextureView view, long sampler, boolean depth) {
        String format = switch (view.texture().getFormat()) {
            case R8_UNORM -> "r8";
            case RGBA8_UNORM -> "rgba8";
            case RGBA8_SNORM -> "rgba8_snorm";
            case RG11B10_FLOAT -> "r11f_g11f_b10f";
            case RGBA16_FLOAT -> "rgba16f";
            case RGBA16_UNORM -> "rgba16";
            case RGBA32_FLOAT -> "rgba32f";
            case R32_FLOAT -> "r32f";
            case D32_FLOAT -> "d32_sfloat";
            default -> throw new IllegalArgumentException("Unexpected format of a sampled image: " + view.texture().getFormat());
        };
        return new NativeGraphicsDescriptors.ImageResource(device, view.vkImageView(), sampler, VK_IMAGE_LAYOUT_GENERAL,
                new NativeGraphicsBindings.ImageMetadata(NativeGraphicsBindings.Dimension.D2, NativeGraphicsBindings.Scalar.FLOAT,
                        format, depth, false, view.getWidth(0), view.getHeight(0), 1, 1, 1), view);
    }

    @Override public void close() {
        for (var resource : owned.reversed()) {
            try { resource.close(); }
            catch (Exception failure) { throw new IllegalStateException("Could not release a pack picture", failure); }
        }
        owned.clear();
    }

    /** On the game's retirement queue, after {@link #close}. */
    void destroy() { samplers.destroy(); }
}
