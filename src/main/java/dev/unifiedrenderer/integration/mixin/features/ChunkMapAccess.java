package dev.unifiedrenderer.integration.mixin.features;

import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(value = ChunkMap.class, remap = false)
public interface ChunkMapAccess {
    /** From any thread; null when the server does not have the chunk. */
    @Invoker("getVisibleChunkIfPresent") ChunkHolder unifiedRenderer$visible(long chunk);
}
