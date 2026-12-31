package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import dev.unifiedrenderer.integration.RendererDiagnostics;
import dev.unifiedrenderer.integration.GameRenderedEnvironment;
import dev.unifiedrenderer.integration.TestTools;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.profiling.FrameCapture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = RenderSystem.class, remap = false)
abstract class RenderSystemMixin {
    @Inject(method = "initRenderer(Lcom/mojang/renderpearl/api/device/GpuDevice;)V",
            at = @At("TAIL"), require = 1)
    private static void unifiedRenderer$reportRenderer(GpuDevice device, CallbackInfo callback) {
        RendererDiagnostics.rendererInitialized(device);
    }

    @Inject(method = "shutdownRenderer()V", at = @At("HEAD"), require = 1)
    private static void unifiedRenderer$releaseBorrowedDevice(CallbackInfo callback) {
        GameRenderedEnvironment.uninstall();
        SceneInputSession.shutdown();
        if (TestTools.ACTIVE != null) TestTools.ACTIVE.shutdown();
        FrameCapture.writeReport();
        RendererDiagnostics.rendererShuttingDown();
    }
}
