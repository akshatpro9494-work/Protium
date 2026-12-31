package dev.unifiedrenderer.integration.mixin;

import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.PreferredGraphicsApi;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** This mod draws with Vulkan only, and the default of some Minecraft versions tries OpenGL first. A player who chose OpenGL keeps it. */
@Mixin(PreferredGraphicsApi.class)
abstract class GraphicsApiMixin {
    @Inject(method = "getBackendsToTry", at = @At("RETURN"))
    private void unifiedRenderer$vulkanFirst(CallbackInfoReturnable<GpuBackend[]> callback) {
        if ((Object) this != PreferredGraphicsApi.DEFAULT || RenderMode.CURRENT != RenderMode.PLAY) return;
        var order = callback.getReturnValue();
        if (order[0] instanceof VulkanBackend) return;
        var first = order[0];
        order[0] = order[1];
        order[1] = first;
    }
}
