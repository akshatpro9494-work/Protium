package dev.unifiedrenderer.server.mixin.chunks;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.server.ChunkTable;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Keeps the {@link ChunkTable} exactly as long valid as the game's own four last chunks. */
@Mixin(value = ServerChunkCache.class, remap = false)
abstract class ServerChunkCacheMixin implements ChunkTable.Owner {
    @Shadow @Final private Thread mainThread;
    @Unique private ChunkTable unifiedRenderer$chunks;

    @Override public ChunkTable unifiedRenderer$chunks() { return unifiedRenderer$chunks; }

    @Inject(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$known(int x, int z, ChunkStatus status, boolean load, CallbackInfoReturnable<ChunkAccess> info) {
        if (status != ChunkStatus.FULL) return;
        var chunk = unifiedRenderer$chunks.get(x, z);
        if (chunk != null) info.setReturnValue(chunk);
    }

    @Inject(method = "getChunkNow", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$knownNow(int x, int z, CallbackInfoReturnable<LevelChunk> info) {
        var chunk = unifiedRenderer$chunks.get(x, z);
        if (chunk != null) info.setReturnValue(chunk);
    }

    /** Only here the game has renewed the ticket that keeps a requested chunk loaded. A chunk from its last four is therefore not remembered. */
    @WrapOperation(method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerChunkCache;storeInCache(JLnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/world/level/chunk/status/ChunkStatus;)V"))
    private void unifiedRenderer$remember(ServerChunkCache self, long place, ChunkAccess chunk, ChunkStatus status, Operation<Void> store, int x, int z, ChunkStatus asked, boolean load) {
        store.call(self, place, chunk, status);
        if (load && status == ChunkStatus.FULL && chunk instanceof LevelChunk full) unifiedRenderer$chunks.put(x, z, full);
    }

    /** The game clears its own once while it is made, too. */
    @Inject(method = "clearCache", at = @At("HEAD"))
    private void unifiedRenderer$forget(CallbackInfo info) {
        if (unifiedRenderer$chunks == null) unifiedRenderer$chunks = new ChunkTable(mainThread);
        else unifiedRenderer$chunks.clear();
    }

    /** The tickets age now, and the next request has to renew them. */
    @Inject(method = "tick", at = @At("HEAD"))
    private void unifiedRenderer$age(CallbackInfo info) { unifiedRenderer$chunks.clear(); }
}
