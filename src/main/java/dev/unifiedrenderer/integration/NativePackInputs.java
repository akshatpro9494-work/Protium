package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule.ColorSide;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule.Stage;
import dev.unifiedrenderer.shader.runtime.PackInputRules;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Group;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Source;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkImageCopy;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Finds the resources of a pack program at its place in the frame. A target is sampled where it is drawn: no pass keeps a
 * copy of its own. Only a program that samples an image it also draws into reads a copy, taken before the draw.
 */
final class NativePackInputs implements AutoCloseable, Destroyable {
    /** An image that a program samples while it draws into it. */
    private record Copy(VulkanGpuTexture source, VulkanGpuTextureView view) {}

    /** @param resources all inputs but the uniforms and those the draw binds itself */
    record Bound(Map<String, NativeGraphicsDescriptors.Resource> resources, Set<Copy> copies) {
        boolean copied() { return !copies.isEmpty(); }

        /** Refreshes what the draw may not read in place; call right before it, outside of rendering. */
        void copy(VkCommandBuffer commands, MemoryStack stack) {
            if (copies.isEmpty()) return;
            var region = VkImageCopy.calloc(1, stack);
            for (var copy : copies) {
                int aspect = copy.source().getFormat().hasColorAspect() ? VK_IMAGE_ASPECT_COLOR_BIT : VK_IMAGE_ASPECT_DEPTH_BIT;
                region.get(0).srcSubresource().aspectMask(aspect).layerCount(1);
                region.get(0).dstSubresource().aspectMask(aspect).layerCount(1);
                region.get(0).extent().set(copy.source().getWidth(0), copy.source().getHeight(0), 1);
                vkCmdCopyImage(commands, copy.source().vkImage(), VK_IMAGE_LAYOUT_GENERAL,
                        ((VulkanGpuTexture) copy.view().texture()).vkImage(), VK_IMAGE_LAYOUT_GENERAL, region);
            }
            VulkanCommandEncoder.memoryBarrier(commands, stack);
        }

    }

    private final org.lwjgl.vulkan.VkDevice device = RendererDiagnostics.borrowedVulkanDevice().vkDevice();
    private final NativeOverworldTargets targets;
    private final NativePackResources fixed;
    private final NativeSamplers samplers = new NativeSamplers(device);
    private final Map<VulkanGpuTexture, Copy> copies = new HashMap<>();
    /** Views of targets without alpha that read one there. */
    private final Map<VulkanGpuTextureView, Long> opaque = new HashMap<>();
    /** Null unless a pass reads it. */
    private final NativeCenterDepth centerDepth;
    private boolean closed, retired;

    /** @param centerDepthHalfLife null when no pass reads the center depth */
    NativePackInputs(NativeOverworldTargets targets, NativePackResources fixed, Float centerDepthHalfLife) {
        this.targets = targets;
        this.fixed = fixed;
        centerDepth = centerDepthHalfLife == null ? null
                : new NativeCenterDepth(targets.depth(0), samplers.get(false, false, false, 1), centerDepthHalfLife);
    }

    /** Before the hand is drawn; does nothing unless a pass reads the center depth. */
    void followCenterDepth(float frameTime) { if (centerDepth != null) centerDepth.advance(frameTime); }

    NativePackResources fixed() { return fixed; }

    /**
     * @param own      samplers the draw binds itself
     * @param attached color images the program draws into
     * @param depth    whether it draws with the scene's depth
     */
    Bound bind(String program, Stage stage, Group group, NativeGraphicsBindings.Plan bindings, LegacyShaderTranslator.Contract contract,
               Set<String> own, List<ColorSide> attached, boolean depth) {
        var names = bindings.descriptors().stream().map(NativeGraphicsBindings.Descriptor::name).collect(Collectors.toSet());
        var resources = new LinkedHashMap<String, NativeGraphicsDescriptors.Resource>();
        var needed = new LinkedHashSet<Copy>();
        for (var descriptor : bindings.descriptors()) {
            String name = descriptor.name();
            if (own.contains(name)) continue;
            switch (descriptor.kind()) {
                case UNIFORM_BUFFER -> { }
                case STORAGE_IMAGE, STORAGE_BUFFER -> resources.put(name, fixed.storage(descriptor, contract));
                case COMBINED_IMAGE_SAMPLER -> {
                    var known = PackInputRules.source(name, names, group, fixed.textures(), fixed.storageSamplers());
                    // Belongs to the texture of the draw, which adds it.
                    if (known.isEmpty() && MaterialTextures.supplies(name)) continue;
                    var source = known.orElseThrow(() -> new IllegalStateException("Unknown sampler " + name + " in " + program));
                    resources.put(name, switch (source) {
                        case Source.Target target -> {
                            var side = stage.current(target.index());
                            yield color(side, stage.mipped().contains(side), attached.contains(side), needed);
                        }
                        case Source.SceneDepth image -> depth(targets.depth(image.index()), depth && image.index() == 0, needed);
                        case Source.CenterDepth ignored -> NativePackResources.image(device, centerDepth.view(),
                                samplers.get(false, false, false, 1), false);
                        default -> fixed.sampled(source, descriptor);
                    });
                }
            }
        }
        return new Bound(Map.copyOf(resources), Set.copyOf(needed));
    }

    private NativeGraphicsDescriptors.ImageResource color(ColorSide side, boolean mips, boolean attached, Set<Copy> needed) {
        var view = attached ? copied(targets.view(side), needed) : mips ? targets.chain(side) : targets.view(side);
        int levels = view.mipLevels();
        var image = NativePackResources.image(device, view, samplers.get(true, levels > 1, false, levels), false);
        if (!targets.opaque(side.target())) return image;
        long read = opaque.computeIfAbsent(view, key -> NativePackResources.rearranged(device, key, VK_COMPONENT_SWIZZLE_IDENTITY,
                VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_IDENTITY, VK_COMPONENT_SWIZZLE_ONE));
        return new NativeGraphicsDescriptors.ImageResource(device, read, image.sampler(), image.layout(), image.metadata(), view);
    }

    private NativeGraphicsDescriptors.ImageResource depth(VulkanGpuTextureView view, boolean attached, Set<Copy> needed) {
        return NativePackResources.image(device, attached ? copied(view, needed) : view, samplers.get(false, false, false, 1), true);
    }

    private VulkanGpuTextureView copied(VulkanGpuTextureView source, Set<Copy> needed) {
        var copy = copies.computeIfAbsent((VulkanGpuTexture) source.texture(), image -> {
            var frontend = RenderSystem.getDevice();
            var texture = frontend.createTexture("Unified copy of " + image.getLabel(), GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                    image.getFormat(), image.getWidth(0), image.getHeight(0), 1, 1);
            return new Copy(image, (VulkanGpuTextureView) frontend.createTextureView(texture));
        });
        needed.add(copy);
        return copy.view();
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (centerDepth != null) centerDepth.close();
        for (var copy : copies.values()) {
            var texture = copy.view().texture();
            copy.view().close();
            texture.close();
        }
        RendererDiagnostics.borrowedVulkanDevice().createCommandEncoder().queueForDestroy(this);
    }

    @Override public void destroy() {
        if (centerDepth != null) centerDepth.destroy();
        samplers.destroy();
        opaque.values().forEach(view -> vkDestroyImageView(device, view, null));
        retired = true;
    }

    boolean retired() { return retired; }
}
