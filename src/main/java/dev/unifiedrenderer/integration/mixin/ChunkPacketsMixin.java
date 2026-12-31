package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.integration.plain.ChunkPackets;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.PacketProcessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Queue;

/** See {@link ChunkPackets}. */
@Mixin(value = PacketProcessor.class, remap = false)
abstract class ChunkPacketsMixin {
    /** The server of a single player world has a processor of its own, on its own thread. */
    @Unique private boolean unifiedRenderer$spread;

    @Inject(method = "processQueuedPackets", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$start(CallbackInfo callback) {
        unifiedRenderer$spread = PlainTerrain.active() && RenderSystem.isOnRenderThread();
        if (unifiedRenderer$spread) ChunkPackets.start();
    }

    @WrapOperation(method = "processQueuedPackets", at = @At(value = "INVOKE", target = "Ljava/util/Queue;isEmpty()Z"), require = 1)
    private boolean unifiedRenderer$enough(Queue<?> packets, Operation<Boolean> original) {
        boolean empty = original.call(packets);
        if (!unifiedRenderer$spread) return empty;
        if (!empty) return ChunkPackets.enough();
        ChunkPackets.done();
        return true;
    }

    @Mixin(value = ClientPacketListener.class, remap = false)
    abstract static class Chunk {
        @Inject(method = "handleLevelChunkWithLight", at = @At("RETURN"), require = 1)
        private void unifiedRenderer$handled(CallbackInfo callback) { ChunkPackets.handledChunk(); }
    }
}
