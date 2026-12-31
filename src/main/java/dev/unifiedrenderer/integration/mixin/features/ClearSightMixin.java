package dev.unifiedrenderer.integration.mixin.features;

import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.settings.Setting;
import net.minecraft.client.renderer.LightmapRenderStateExtractor;
import net.minecraft.client.renderer.state.LightmapRenderState;
import org.joml.Vector3fc;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Everything that is lit takes its light from this one map, whoever draws it, so nothing has to be built again. */
@Mixin(value = LightmapRenderStateExtractor.class, remap = false)
abstract class ClearSightMixin {
    @Shadow @Final public static Vector3fc WHITE;

    @Inject(method = "extract", at = @At("RETURN"))
    private void unifiedRenderer$bright(LightmapRenderState state, float partialTick, CallbackInfo callback) {
        if (!Features.on(Setting.CLEAR_SIGHT)) return;
        state.ambientColor = WHITE;
        state.darknessEffectScale = 0;
        state.bossOverlayWorldDarkening = 0;
    }
}
