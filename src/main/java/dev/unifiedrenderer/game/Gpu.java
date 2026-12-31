package dev.unifiedrenderer.game;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.RenderPassLayouts;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.blaze3d.pipeline.RenderTarget;
import java.util.OptionalDouble;
import java.util.Optional;
import java.util.function.Supplier;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.ColorTargetState;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.frontend.FrontendCommandEncoder;
import net.minecraft.resources.Identifier;

import java.util.List;

/**
 * The graphics calls that Minecraft's versions spell differently. The classes of this package are the only ones that know a
 * version: each version has its own, and everything else is the same source for all.
 */
public final class Gpu {
    private Gpu() {}

    /** The Vulkan encoder behind one of the game's, or null. */
    public static VulkanCommandEncoder vulkan(CommandEncoder encoder) {
        return encoder instanceof FrontendCommandEncoder front && front.backend() instanceof VulkanCommandEncoder vulkan ? vulkan : null;
    }

    public static boolean inPass(CommandEncoder encoder) { return ((FrontendCommandEncoder) encoder).isInRenderPass(); }

    /** @param then runs once the picture is in the buffer */
    public static void copy(CommandEncoder encoder, GpuTexture from, GpuBuffer to, long offset, Runnable then, int level) {
        encoder.copyTextureToBuffer(from, to, offset, level);
        vulkan(encoder).queueForDestroy(then::run);
    }

    public static void copy(CommandEncoder encoder, GpuTexture from, GpuBuffer to, long offset, Runnable then, int level, int x, int y, int width, int height) {
        encoder.copyTextureToBuffer(from, to, offset, level, x, y, width, height);
        vulkan(encoder).queueForDestroy(then::run);
    }

    public static void pipeline(RenderPass pass, RenderPipeline pipeline) { pass.setPipeline(RenderSystem.getCompiledPipeline(pipeline, pass.activeSubpass())); }

    public static void texture(RenderPass pass, String name, GpuTextureView view, GpuSampler sampler) { pass.setUniform(name, view, sampler); }

    public static List<ColorTargetState> targets(RenderPipeline pipeline) { return pipeline.getColorTargetStates(); }

    public static Identifier shader(RenderPipeline pipeline, ShaderType type) { return pipeline.getShaders().get(type); }

    public static String source(ShaderSource sources, Identifier shader, ShaderType type) { return sources.getShader(shader, type); }

    /** Lets the game's shared index buffers reach the size that was asked for. */
    public static void growIndices() { RenderSystem.resizeAllAutoStorageIndexBuffers(); }

    /** Begins to draw to one picture, or to one with a depth. */
    public static RenderPass pass(CommandEncoder encoder, Supplier<String> name, GpuTextureView color) { return encoder.createRenderPass(name, RenderPassLayouts.COLOR_ONLY, color, Optional.empty()); }

    public static RenderPass pass(CommandEncoder encoder, Supplier<String> name, GpuTextureView color, GpuTextureView depth, OptionalDouble clear) {
        return encoder.createRenderPass(name, RenderPassLayouts.COLOR_DEPTH, color, Optional.empty(), depth, clear);
    }

    /** Draws the game's glow around creatures over a picture. */
    public static void blend(RenderTarget glow, GpuTextureView over, GpuTextureView depth) { glow.blitAndBlendToTexture(over); }

    /** What a pipeline of the game draws to. */
    public static GpuFormat format(ColorTargetState target) { return Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture().getFormat(); }
}
