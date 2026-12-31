package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.UberGpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.device.GpuDevice;
import dev.unifiedrenderer.integration.GameTerrainPages;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Supplier;

/** See {@link GameTerrainPages}. */
@Mixin(value = UberGpuBuffer.UberGpuBufferHeap.class, remap = false)
abstract class GameTerrainPageMixin implements GameTerrainPages.Page {
    @Shadow @Final @Mutable private GpuBuffer gpuBuffer;

    @Override public GpuBuffer unifiedRenderer$buffer() { return gpuBuffer; }
    @Override public void unifiedRenderer$buffer(GpuBuffer buffer) { gpuBuffer = buffer; }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuDevice;createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/renderpearl/api/buffers/GpuBuffer;"))
    private GpuBuffer unifiedRenderer$place(GpuDevice device, Supplier<String> name, int usage, long bytes, Operation<GpuBuffer> original) {
        var page = GameTerrainPages.create(usage, bytes);
        return page != null ? page : original.call(device, name, usage, bytes);
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void unifiedRenderer$created(CallbackInfo callback) { GameTerrainPages.created(this); }
}
