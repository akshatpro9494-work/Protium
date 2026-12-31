package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = ItemFeatureRenderer.class, remap = false)
abstract class ItemFeatureEmissionMixin {
    @Shadow
    private void prepareSubmit(ItemFeatureRenderer.Submit submit) { throw new AssertionError(); }

    @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/ItemFeatureRenderer;prepareSubmit(Lnet/minecraft/client/renderer/feature/ItemFeatureRenderer$Submit;)V"))
    private void unifiedRenderer$prepareItem(ItemFeatureRenderer renderer, ItemFeatureRenderer.Submit submit) {
        boolean capture = GameFeatureInputs.capturing() && GameFeatureInputs.beginEmission(submit, submit.pose(),
                "ITEM", submit.displayContext().name(), submit.lightCoords(), submit.overlayCoords(), null);
        boolean rendered = false;
        try {
            prepareSubmit(submit);
            rendered = true;
        } finally {
            if (capture) GameFeatureInputs.endEmission(rendered);
        }
    }
}
