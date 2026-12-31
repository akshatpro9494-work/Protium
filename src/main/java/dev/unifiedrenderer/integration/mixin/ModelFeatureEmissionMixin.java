package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = ModelFeatureRenderer.class, remap = false)
abstract class ModelFeatureEmissionMixin {
    @Shadow
    private <S> void prepareModel(ModelFeatureRenderer.Submit<S> submit) { throw new AssertionError(); }

    @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/ModelFeatureRenderer;prepareModel(Lnet/minecraft/client/renderer/feature/ModelFeatureRenderer$Submit;)V"))
    private <S> void unifiedRenderer$prepareModel(ModelFeatureRenderer renderer, ModelFeatureRenderer.Submit<S> submit) {
        boolean capture = GameFeatureInputs.capturing() && GameFeatureInputs.beginEmission(submit, submit.pose(),
                "MODEL", null, submit.lightCoords(), submit.overlayCoords(), submit.tintedColor());
        boolean rendered = false;
        try {
            prepareModel(submit);
            rendered = true;
        } finally {
            if (capture) GameFeatureInputs.endEmission(rendered);
        }
    }
}
