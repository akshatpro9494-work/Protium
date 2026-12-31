package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.StagingBuffer;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.unifiedrenderer.integration.GameTerrainPages;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** What the game writes into a page while the page moves has to reach both copies. See {@link GameTerrainPages}. */
@Mixin(value = UberGpuBuffer.class, remap = false)
abstract class GameTerrainWriteMixin {
    @WrapOperation(method = "uploadStagedAllocations", at = @At(value = "INVOKE", target = "Lcom/mojang/blaze3d/vertex/StagingBuffer$Uploader;copyTo(Lcom/mojang/blaze3d/vertex/StagingBuffer$BufferHandle;Lcom/mojang/renderpearl/api/buffers/GpuBuffer;J)V"))
    private void unifiedRenderer$write(StagingBuffer.Uploader uploader, StagingBuffer.BufferHandle from, GpuBuffer page, long offset, Operation<Void> original) {
        original.call(uploader, from, page, offset);
        var copy = GameTerrainPages.copyOf(page);
        if (copy != null) original.call(uploader, from, copy, offset);
    }
}
