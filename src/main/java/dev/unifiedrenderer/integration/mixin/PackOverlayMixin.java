package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.unifiedrenderer.integration.NativePresentation;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.client.renderer.ScreenEffectRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The pack turns off the game's underwater overlay and vignette (shaders.properties) and has its own. */
@Mixin(value = ScreenEffectRenderer.class, remap = false)
abstract class PackOverlayMixin {
    @Inject(method = "submitWater", at = @At("HEAD"), cancellable = true)
    private static void unifiedRenderer$noWaterOverlay(PlayerRenderState.WaterOverlay overlay, PoseStack pose, SubmitNodeCollector collector, CallbackInfo callback) {
        if (NativePresentation.presentedThisFrame()) callback.cancel();
    }

    @Mixin(value = Hud.class, remap = false)
    abstract static class Vignette {
        // The GUI is extracted before the world is drawn, so this is about the frame before.
        @Inject(method = "extractVignette", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$noVignette(GuiGraphicsExtractor graphics, Entity camera, CallbackInfo callback) {
            if (NativePresentation.presentedThisFrame()) callback.cancel();
        }
    }
}
