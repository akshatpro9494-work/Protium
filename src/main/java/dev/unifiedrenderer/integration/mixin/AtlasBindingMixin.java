package dev.unifiedrenderer.integration.mixin;

import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.frontend.FrontendRenderPass;
import dev.unifiedrenderer.integration.GameAtlasInputs;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = FrontendRenderPass.class, remap = false)
abstract class AtlasBindingMixin {
    @Inject(method = "setUniform(Ljava/lang/String;Lcom/mojang/renderpearl/api/textures/GpuTextureView;Lcom/mojang/renderpearl/api/textures/GpuSampler;)V",
            at = @At("RETURN"), require = 1)
    private void unifiedRenderer$observeAlbedo(String name, GpuTextureView view, GpuSampler sampler, CallbackInfo callback) {
        GameAtlasInputs.observe(name, view);
    }
}
