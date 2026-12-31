package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.unifiedrenderer.integration.scene.FabricSubmit;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Items and block models with faces of a mod, such as a glow, leave the game's own feature renderers for Fabric's.
 * Nothing here applies without Fabric API.
 */
@Pseudo
@Mixin(targets = {"net.fabricmc.fabric.api.client.renderer.v1.render.submit.ExtendedItemSubmit",
        "net.fabricmc.fabric.api.client.renderer.v1.render.submit.ExtendedBlockModelSubmit"}, remap = false)
abstract class FabricFeatureMixin implements FabricSubmit {
    @Inject(method = "<init>", at = @At("RETURN"), require = 0)
    private void unifiedRenderer$associateOwner(CallbackInfo callback) {
        GameFeatureInputs.captureSubmit(this);
    }

    @Pseudo
    @Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.render.ExtendedItemFeatureRenderer", remap = false)
    abstract static class Items {
        @Inject(method = "prepareSubmit", at = @At("HEAD"), require = 0)
        private void unifiedRenderer$beginItem(@Coerce Object submit, CallbackInfo callback) {
            GameFeatureInputs.beginEmission((FabricSubmit) submit);
        }

        @Inject(method = "prepareSubmit", at = @At("RETURN"), require = 0)
        private void unifiedRenderer$endItem(CallbackInfo callback) {
            GameFeatureInputs.endEmission(true);
        }
    }

    /** The outer iterator encloses one submission, including all of its model parts. */
    @Pseudo
    @Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.render.ExtendedBlockModelFeatureRenderer", remap = false)
    abstract static class BlockModels {
        @Inject(method = "buildGroup", at = @At(value = "INVOKE", target = "Ljava/util/Iterator;hasNext()Z", ordinal = 0), require = 0)
        private void unifiedRenderer$endBlockModel(CallbackInfo callback) {
            GameFeatureInputs.endEmission(true);
        }

        @ModifyExpressionValue(method = "buildGroup", at = @At(value = "INVOKE", target = "Ljava/util/Iterator;next()Ljava/lang/Object;", ordinal = 0), require = 0)
        private Object unifiedRenderer$beginBlockModel(Object submit) {
            GameFeatureInputs.beginEmission((FabricSubmit) submit);
            return submit;
        }
    }
}
