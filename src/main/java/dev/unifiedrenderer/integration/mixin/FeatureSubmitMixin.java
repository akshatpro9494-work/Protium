package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer;
import net.minecraft.client.renderer.feature.CustomFeatureRenderer;
import net.minecraft.client.renderer.feature.FlameFeatureRenderer;
import net.minecraft.client.renderer.feature.ItemFeatureRenderer;
import net.minecraft.client.renderer.feature.LeashFeatureRenderer;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.feature.MovingBlockFeatureRenderer;
import net.minecraft.client.renderer.feature.ShapeOutlineFeatureRenderer;
import net.minecraft.client.renderer.feature.TextFeatureRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = {ModelFeatureRenderer.Submit.class, ItemFeatureRenderer.Submit.class,
        BlockModelFeatureRenderer.Submit.class, CustomFeatureRenderer.Submit.class, TextFeatureRenderer.Submit.class,
        FlameFeatureRenderer.Submit.class, LeashFeatureRenderer.Submit.class, ShapeOutlineFeatureRenderer.Submit.class}, remap = false)
abstract class FeatureSubmitMixin {
    @Inject(method = "<init>", at = @At("RETURN"))
    private void unifiedRenderer$associateOwner(CallbackInfo callback) {
        GameFeatureInputs.captureSubmit(this);
    }

    @Mixin(value = MovingBlockFeatureRenderer.Submit.class, remap = false)
    abstract static class MovingBlock {
        @Inject(method = "<init>", at = @At("RETURN"))
        private void unifiedRenderer$associateMovingBlock(CallbackInfo callback) {
            if (!GameFeatureInputs.capturing()) return;
            var submit = (MovingBlockFeatureRenderer.Submit) (Object) this;
            GameFeatureInputs.captureMovingSubmit(submit, submit.movingBlockRenderState().blockState);
        }
    }
}
