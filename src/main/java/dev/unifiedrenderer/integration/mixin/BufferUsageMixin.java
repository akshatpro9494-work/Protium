package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.game.Terrain;
import com.mojang.renderpearl.backend.vulkan.VulkanTransientMemory;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.unifiedrenderer.integration.GraphicsStorageFeatures;
import org.lwjgl.vulkan.VK10;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Mesh shaders read vertices as storage, which the game has no name for. */
@Mixin(value = VulkanConst.class, remap = false)
abstract class BufferUsageMixin {
    @Inject(method = "bufferUsageToVk", at = @At("RETURN"), cancellable = true, require = 1)
    private static void unifiedRenderer$readableVertices(int usage, CallbackInfoReturnable<Integer> callback) {
        if ((usage & (GpuBuffer.USAGE_VERTEX | Terrain.VERTICES)) != 0 && GraphicsStorageFeatures.anyMeshShaders())
            callback.setReturnValue(callback.getReturnValueI() | VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
    }

    /** The memory for data of one frame has every usage that the game knows. */
    @Mixin(value = VulkanTransientMemory.class, remap = false)
    abstract static class OfOneFrame {
        @ModifyConstant(method = "allocateVulkanBlock", constant = @Constant(intValue = 471), require = 1)
        private int unifiedRenderer$readable(int usage) {
            return GraphicsStorageFeatures.anyMeshShaders() ? usage | VK10.VK_BUFFER_USAGE_STORAGE_BUFFER_BIT : usage;
        }
    }
}
