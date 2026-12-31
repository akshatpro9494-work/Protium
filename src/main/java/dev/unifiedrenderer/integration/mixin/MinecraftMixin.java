package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.profiling.FrameCapture;
import dev.unifiedrenderer.profiling.FrameTimeline;
import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.LiveWorldRenderer;
import dev.unifiedrenderer.integration.MinecraftFrameInputs;
import dev.unifiedrenderer.integration.TestTools;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Where the frames of the game begin and end. */
@Mixin(value = Minecraft.class, remap = false)
abstract class MinecraftMixin {
    // Record only opt-in, owned offscreen work immediately before vanilla submits its shared encoder.
    @Inject(method = "renderFrame(Z)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V", shift = At.Shift.BEFORE), require = 1)
    private void unifiedRenderer$offscreenProbe(boolean renderLevel, CallbackInfo callback) {
        if (LiveWorldRenderer.instance() != null) {
            FrameTimeline.lap("game render");
            LiveWorldRenderer.instance().tick();
            if (TestTools.ACTIVE != null) TestTools.ACTIVE.afterFrame(true);
            FrameTimeline.lap("mod tick");
            return;
        }
        if (RenderMode.CURRENT.rendersNatively()) LiveWorldRenderer.finishTerrainBuilds();
        if (TestTools.ACTIVE != null) TestTools.ACTIVE.afterFrame(false);
    }
    @Inject(method = "renderFrame(Z)V", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$beginRenderFrame(boolean renderLevel, CallbackInfo callback) {
        FrameTimeline.lap("game ticks");
        MinecraftFrameInputs.beginFrame();
    }

    @Inject(method = "renderFrame(Z)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/device/GpuSurface;acquireNextTexture()V", shift = At.Shift.AFTER), require = 1)
    private void unifiedRenderer$timeAcquire(boolean renderLevel, CallbackInfo callback) { FrameTimeline.lap("acquire"); }

    @Inject(method = "renderFrame(Z)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;extract(Lnet/minecraft/client/DeltaTracker;Z)V"), require = 1)
    private void unifiedRenderer$timeUpdate(boolean renderLevel, CallbackInfo callback) { FrameTimeline.lap("update"); }

    @Inject(method = "renderFrame(Z)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;render()V"), require = 1)
    private void unifiedRenderer$timeExtract(boolean renderLevel, CallbackInfo callback) { FrameTimeline.lap("extract"); }

    @Inject(method = "renderFrame(Z)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V", shift = At.Shift.AFTER), require = 1)
    private void unifiedRenderer$timeGpuWait(boolean renderLevel, CallbackInfo callback) { FrameTimeline.lap("submit and GPU wait"); }

    @Inject(method = "renderFrame(Z)V", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V", shift = At.Shift.AFTER), require = 1)
    private void unifiedRenderer$timePresent(boolean renderLevel, CallbackInfo callback) { FrameTimeline.lap("present"); }

    @Inject(method = "runTick(Z)V", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$beginIteration(boolean renderLevel, CallbackInfo callback) {
        SceneInputSession.ensureInstalled();
        if (TestTools.ACTIVE != null) TestTools.ACTIVE.beginIteration();
        FrameCapture.beginFrame();
        FrameTimeline.beginFrame();
    }

    @Inject(method = "onGameLoadFinished", at = @At("TAIL"), require = 1)
    private void unifiedRenderer$loaded(CallbackInfo callback) { LiveWorldRenderer.gameLoaded(); }

    @Inject(method = "tick()V", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$clientTick(CallbackInfo callback) {
        if (TestTools.ACTIVE != null) TestTools.ACTIVE.clientTick((Minecraft) (Object) this);
    }

    @Inject(method = "runTick(Z)V", at = @At("RETURN"), require = 1)
    private void unifiedRenderer$endIteration(boolean renderLevel, CallbackInfo callback) {
        FrameCapture.endFrame();
        FrameTimeline.lap("frame end");
        if (TestTools.ACTIVE != null) TestTools.ACTIVE.endIteration();
    }
}
