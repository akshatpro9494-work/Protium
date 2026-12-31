package dev.unifiedrenderer.integration.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.unifiedrenderer.integration.GamePipelines;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = VulkanRenderPipeline.class, remap = false)
abstract class VulkanRenderPipelineMixin {
    @Inject(method = "destroy", at = @At("HEAD"))
    private void unifiedRenderer$destroyed(CallbackInfo callback) { GamePipelines.destroyed((VulkanRenderPipeline) (Object) this); }
}
