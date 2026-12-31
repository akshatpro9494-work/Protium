package dev.unifiedrenderer.integration.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import dev.unifiedrenderer.integration.MinecraftFrameInputs;
import dev.unifiedrenderer.integration.GameInputDispatch;
import dev.unifiedrenderer.integration.LiveWorldRenderer;
import dev.unifiedrenderer.integration.NativePresentation;
import dev.unifiedrenderer.integration.TestTools;
import com.mojang.blaze3d.pipeline.RenderTarget;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Observe the exact post-bob/post-portal projection uploaded for the world, without changing it. */
@Mixin(value = GameRenderer.class, remap = false)
abstract class GameRendererMixin {
    @Redirect(method = "render()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;renderLevel()V"), require = 1)
    private void unifiedRenderer$featureFrame(GameRenderer renderer) {
        GameFeatureInputs.beginFrame();
        NativePresentation.beginFrame();
        boolean rendered = false;
        try {
            renderer.renderLevel();
            rendered = true;
        } finally {
            GameFeatureInputs.endFrame(rendered);
        }
    }

    @Redirect(method = "renderLevel()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"), require = 1)
    private GpuBufferSlice unifiedRenderer$captureNativeProjection(ProjectionMatrixBuffer buffer, Matrix4f projection) {
        GpuBufferSlice uploaded = buffer.getBuffer(projection);
        MinecraftFrameInputs.capture((GameRenderer) (Object) this, projection);
        return uploaded;
    }

    @Inject(method = "renderLevel()V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;render3dHud(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/OptionsRenderState;Z)V",
            shift = At.Shift.BEFORE), require = 1)
    private void unifiedRenderer$worldInputsReady(CallbackInfo callback) {
        GameInputDispatch.worldInputsReady();
        NativePresentation.beforeHud();
    }

    /** The pack draws the first-person hand into its own image; on presented frames the vanilla hand would be a second copy. */
    @Redirect(method = "render3dHud", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;renderItemInHand(Lnet/minecraft/client/renderer/state/level/CameraRenderState;Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lcom/mojang/renderpearl/api/textures/GpuTextureView;)V"),
            require = 1, allow = 1)
    private void unifiedRenderer$vanillaHand(GameRenderer renderer, net.minecraft.client.renderer.state.level.CameraRenderState camera,
            net.minecraft.client.renderer.state.level.PlayerRenderState player, com.mojang.renderpearl.api.textures.GpuTextureView depth) {
        if (!NativePresentation.presentedThisFrame()) renderItemInHand(camera, player, depth);
    }

    @Shadow
    private void renderItemInHand(net.minecraft.client.renderer.state.level.CameraRenderState camera,
            net.minecraft.client.renderer.state.level.PlayerRenderState player, com.mojang.renderpearl.api.textures.GpuTextureView depth) {
        throw new AssertionError();
    }

    @Inject(method = "close", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$shutDown(CallbackInfo callback) { LiveWorldRenderer.shutdown(); }

    @Mixin(value = LevelRenderer.class, remap = false)
    abstract static class PreparedWorld {
        @Shadow @Final private RenderTarget entityOutlineTarget;
        @Shadow private boolean currentFrameRendersEntityOutline;

        @Inject(method = "executeOutline", at = @At("RETURN"), require = 1)
        private void unifiedRenderer$outlineMask(CallbackInfo ci) {
            if (TestTools.ACTIVE != null && currentFrameRendersEntityOutline) TestTools.ACTIVE.outlineDrawn(entityOutlineTarget);
        }

        @Inject(method = "blitEntityOutline", at = @At("HEAD"), require = 1)
        private void unifiedRenderer$outlineComposite(CallbackInfo ci) {
            if (TestTools.ACTIVE != null) TestTools.ACTIVE.outlineFinished(entityOutlineTarget, currentFrameRendersEntityOutline);
        }

        @Inject(method = "blitEntityOutline", at = @At("RETURN"), require = 1)
        private void unifiedRenderer$outlined(CallbackInfo ci) {
            NativePresentation.afterOutline();
        }

        @Redirect(method = "render", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;"), require = 1)
        private FeatureRenderDispatcher.PreparedFrame unifiedRenderer$beforeScene(FeatureRenderDispatcher dispatcher, SubmitNodeStorage submits) {
            var prepared = dispatcher.prepareFrame(submits);
            GameFeatureInputs.preparedOrder(submits, prepared);
            GameInputDispatch.worldTerrainReady();
            return prepared;
        }

        @Inject(method = "render", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher$PreparedFrame;close()V"), require = 1)
        private void unifiedRenderer$afterScene(CallbackInfo callback) {
            GameInputDispatch.worldSceneFinished();
        }
    }

    @Mixin(value = FeatureRenderDispatcher.class, remap = false)
    interface FeatureBuffers {
        @Accessor("stagedVertexBuffer") StagedVertexBuffer unifiedRenderer$stagedFeatures();
    }

    @Mixin(value = FeatureRenderDispatcher.PreparedFrame.class, remap = false)
    interface PreparedPhaseGroups extends GameFeatureInputs.PreparedOrder {
        @Override
        @Accessor("groupsByPhase") java.util.Map<FeatureRenderPhase<?>, java.util.List<?>> unifiedRenderer$groupsByPhase();
    }
}
