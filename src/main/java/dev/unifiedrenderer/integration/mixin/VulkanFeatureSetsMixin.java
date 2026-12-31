package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.game.DeviceSetup;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import dev.unifiedrenderer.integration.GraphicsStorageFeatures;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Exact 26.3 public preselection entry point; vanilla checks support and writes the actual device-create features. */
@Mixin(value=VulkanFeatureSets.class,remap=false)
abstract class VulkanFeatureSetsMixin {
    @Inject(method="requiredFeatureSets()Ljava/util/Set;",at=@At("RETURN"),cancellable=true,require=1)
    private static void unifiedRenderer$requireGraphicsStorage(CallbackInfoReturnable<Set<FeatureSet>> callback){
        callback.setReturnValue(DeviceSetup.with(callback.getReturnValue(), GraphicsStorageFeatures.required()));
    }

    @Inject(method = "optionalFeatureSets()Ljava/util/Set;", at = @At("RETURN"), cancellable = true, require = 1)
    private static void unifiedRenderer$useWhatIsThere(CallbackInfoReturnable<Set<FeatureSet>> callback) {
        callback.setReturnValue(DeviceSetup.with(callback.getReturnValue(), GraphicsStorageFeatures.optional()));
    }
}
