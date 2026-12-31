package dev.unifiedrenderer.integration.mixin.features;

import dev.unifiedrenderer.integration.features.minimap.Minimap;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tells the map what it has to paint again. */
@Mixin(value = ClientLevel.class, remap = false)
abstract class MinimapMixin {
    @Inject(method = "onChunkLoaded", at = @At("TAIL"))
    private void unifiedRenderer$came(ChunkPos chunk, CallbackInfo callback) { Minimap.changed(chunk.x(), chunk.z()); }

    @Inject(method = "sendBlockUpdated", at = @At("TAIL"))
    private void unifiedRenderer$block(BlockPos at, BlockState before, BlockState now, int flags, CallbackInfo callback) { Minimap.changed(at.getX() >> 4, at.getZ() >> 4); }
}
