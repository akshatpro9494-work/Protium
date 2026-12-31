package dev.unifiedrenderer.integration.mixin;

import java.util.function.Supplier;
import java.util.OptionalDouble;
import java.util.Optional;
import org.joml.Vector4fc;
import org.joml.Vector4f;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.SkyRenderer;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.api.pipeline.RenderPassLayout;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import dev.unifiedrenderer.game.WorldState;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.GpuSampler;
import dev.unifiedrenderer.integration.features.look.Glass;
import dev.unifiedrenderer.integration.plain.PlainPipelines;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.OptionsRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Our own terrain draws inside the game's frame while no shader pack is selected; see {@link PlainTerrain}. */
@Mixin(value = LevelRenderer.class, remap = false)
abstract class PlainTerrainDrawsMixin {
    @Shadow @Final private ObjectArrayList<SectionRenderDispatcher.RenderSection> visibleSections;
    @Shadow @Final private OptionsRenderState optionsRenderState;
    @Shadow @Final private LevelRenderState levelRenderState;
    @Shadow @Final private GameRenderer gameRenderer;
    @Shadow private GpuSampler chunkLayerSampler;

    // After the injector of VanillaWorldMixin, which leaves the draws out of frames a native image covers.
    @Inject(method = {"prepareChunkRenders", "prepareChunkRendersIndirect"}, at = @At("HEAD"), cancellable = true, require = 2)
    private void unifiedRenderer$plainDraws(Matrix4fc view, boolean order, CallbackInfoReturnable<ChunkSectionsToRender> callback) {
        if (!PlainTerrain.active()) return;
        callback.setReturnValue(PlainTerrain.prepare(visibleSections, view, order, WorldState.fade(optionsRenderState.chunkSectionFadeInTime),
                levelRenderState.cameraRenderState.pos, !WorldState.wireframe(levelRenderState) && !optionsRenderState.improvedFog));
    }

    // The game clears its picture and draws the sky in the pass that also draws the terrain. Ours is drawn between two passes, so
    // the sky then gets one of its own. By now everything the terrain shaders read is set.
    @WrapOperation(method = "lambda$addMainPass$0", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/Optional;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Ljava/util/OptionalDouble;)Lcom/mojang/renderpearl/api/commands/RenderPass;"), require = 1)
    private RenderPass unifiedRenderer$opaqueTerrain(CommandEncoder encoder, Supplier<String> name, RenderPassLayout layout, GpuTextureView color, Optional<Vector4fc> clear,
            GpuTextureView depth, OptionalDouble far, Operation<RenderPass> original) {
        unifiedRenderer$skyDrawn = PlainTerrain.waiting();
        if (!unifiedRenderer$skyDrawn) return original.call(encoder, name, layout, color, clear, depth, far);
        try (var pass = original.call(encoder, name, layout, color, clear, depth, far)) {
            RenderSystem.bindDefaultUniforms(pass);
            if (shouldRenderSky()) skyRenderer.render(levelRenderState.skyRenderState, pass, levelRenderState.cameraRenderState.fogData.color);
        }
        PlainTerrain.recordOpaque(chunkLayerSampler, gameRenderer.lightmap());
        return original.call(encoder, name, layout, color, Optional.empty(), depth, OptionalDouble.empty());
    }
    @WrapWithCondition(method = "lambda$addMainPass$0", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/SkyRenderer;render(Lnet/minecraft/client/renderer/state/level/SkyRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;Lorg/joml/Vector4f;)V"), require = 1)
    private boolean unifiedRenderer$skyOnce(SkyRenderer renderer, SkyRenderState state, RenderPass pass, Vector4f fog) { return !unifiedRenderer$skyDrawn; }
    @Unique private boolean unifiedRenderer$skyDrawn;
    @Shadow private SkyRenderer skyRenderer;
    @Shadow private boolean shouldRenderSky() { throw new AssertionError(); }

    @Mixin(value = ChunkSectionsToRender.DrawIndirect.class, remap = false)
    abstract static class Draws implements PlainTerrain.Drawn {
        @Unique private boolean unifiedRenderer$small;
        @Override public void unifiedRenderer$small() { unifiedRenderer$small = true; }

        @WrapOperation(method = "render", at = @At(value = "INVOKE",
                target = "Lcom/mojang/blaze3d/systems/RenderSystem;getCompiledPipeline(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout$Subpass;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;"), require = 1)
        private CompiledRenderPipeline unifiedRenderer$smallPipeline(RenderPipeline pipeline, RenderPassLayout.Subpass subpass, Operation<CompiledRenderPipeline> original) {
            return original.call(unifiedRenderer$small ? PlainPipelines.of(pipeline) : pipeline, subpass);
        }
    }

    @Mixin(targets = "net.minecraft.client.renderer.ShaderManager$Configs", remap = false)
    abstract static class Sources {
        @Inject(method = "getShader", at = @At("HEAD"), cancellable = true, require = 1)
        private void unifiedRenderer$smallShader(Identifier id, ShaderType type, CallbackInfoReturnable<String> callback) {
            var source = Glass.source(id, type);
            if (source == null && PlainTerrain.POSSIBLE) source = PlainPipelines.source((ShaderSource) this, id, type);
            if (source != null) callback.setReturnValue(source);
        }
    }
}
