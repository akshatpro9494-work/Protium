package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer;
import net.minecraft.client.renderer.feature.CustomFeatureRenderer;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The outer iterator encloses one native submission, including all of its model parts. */
@Mixin(value = {BlockModelFeatureRenderer.class, CustomFeatureRenderer.class}, remap = false)
abstract class InlineFeatureEmissionMixin {
    @Inject(method = "buildGroup", at = @At(value = "INVOKE", target = "Ljava/util/Iterator;hasNext()Z", ordinal = 0), require = 1)
    private void unifiedRenderer$closePreviousSubmission(CallbackInfo callback) {
        GameFeatureInputs.endEmission(true);
    }

    @Mixin(value = BlockModelFeatureRenderer.class, remap = false)
    abstract static class BlockModel {
        @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/feature/BlockModelFeatureRenderer$Submit;renderType()Lnet/minecraft/client/renderer/rendertype/RenderType;"), require = 1)
        private RenderType unifiedRenderer$beginBlockModel(BlockModelFeatureRenderer.Submit submit) {
            if (GameFeatureInputs.capturing()) {
                GameFeatureInputs.beginEmission(submit, submit.pose(), "BLOCK_MODEL", null,
                        submit.lightCoords(), submit.overlayCoords(), submit.tintColor());
            }
            return submit.renderType();
        }
    }

    @Mixin(value = CustomFeatureRenderer.class, remap = false)
    abstract static class Custom {
        @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/feature/CustomFeatureRenderer$Submit;renderType()Lnet/minecraft/client/renderer/rendertype/RenderType;"), require = 1)
        private RenderType unifiedRenderer$beginCustom(CustomFeatureRenderer.Submit submit) {
            if (GameFeatureInputs.capturing()) {
                GameFeatureInputs.beginEmission(submit, submit.pose(), "CUSTOM", null, null, null, null);
            }
            return submit.renderType();
        }
    }
}
