package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.platform.Lighting;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import dev.unifiedrenderer.integration.NativePresentation;
import dev.unifiedrenderer.integration.VanillaWorldDraws;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Leaves out the game's own world drawing on frames that a native image replaces. Extraction, section compilation and
 * upload still run, and the entity outline still draws because the game blends it over the native image.
 */
@Mixin(value = LevelRenderer.class, remap = false)
abstract class VanillaWorldMixin {
    @Shadow @Final private GameRenderer gameRenderer;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow private GpuSampler chunkLayerSampler;
    @Shadow private boolean currentFrameRendersEntityOutline;

    @Shadow private void executeOutline(FeatureRenderDispatcher.PreparedFrame prepared) { throw new AssertionError(); }

    @Inject(method = {"addSkyPass", "addCloudsPass"}, at = @At("HEAD"), cancellable = true, require = 2)
    private void unifiedRenderer$skipSky(FrameGraphBuilder graph, GpuBufferSlice fog, CallbackInfo callback) {
        if (NativePresentation.replacesWorld()) callback.cancel();
    }
    @Inject(method = {"prepareChunkRenders", "prepareChunkRendersIndirect"}, at = @At("HEAD"), cancellable = true, require = 2)
    private void unifiedRenderer$skipSections(Matrix4fc view, boolean oit, CallbackInfoReturnable<ChunkSectionsToRender> callback) {
        if (NativePresentation.replacesWorld()) callback.setReturnValue(null);
    }

    @Inject(method = "lambda$addMainPass$0", at = @At("HEAD"), cancellable = true, require = 1)
    private void unifiedRenderer$skipMain(GpuBufferSlice fog, FeatureRenderDispatcher.PreparedFrame prepared, boolean oit,
            ChunkSectionsToRender sections, boolean wireframe, boolean alwaysOnTop, CallbackInfo callback) {
        if (!NativePresentation.replacesWorld()) return;
        callback.cancel();
        // State the skipped pass leaves for later drawing and for the next vanilla frame.
        RenderSystem.setShaderFog(fog);
        if (levelRenderState.shouldResetChunkLayerSampler && chunkLayerSampler != null) {
            chunkLayerSampler.close();
            chunkLayerSampler = null;
        }
        Gpu.growIndices();
        if (currentFrameRendersEntityOutline) {
            gameRenderer.lighting().setupFor(Lighting.Entry.LEVEL);
            executeOutline(prepared);
        }
        NativePresentation.drawDebugShapes(prepared);
    }

    @Inject(method = "render", at = @At(value = "INVOKE",
            target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V"), require = 1)
    private void unifiedRenderer$beginGraph(CallbackInfo callback) { VanillaWorldDraws.begin(currentFrameRendersEntityOutline); }

    @Inject(method = "render", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder;execute(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;Lcom/mojang/blaze3d/framegraph/FrameGraphBuilder$Inspector;)V"), require = 1)
    private void unifiedRenderer$endGraph(CallbackInfo callback) { VanillaWorldDraws.end(); }

    @Mixin(value = VulkanRenderPass.class, remap = false)
    abstract static class Draws {
        @Inject(method = {"drawIndexed", "multiDrawIndexed*", "drawIndexedIndirect", "draw", "multiDraw*", "drawIndirect"},
                at = @At("HEAD"), require = 8)
        private void unifiedRenderer$count(CallbackInfo callback) { VanillaWorldDraws.draw(); }
    }
}
