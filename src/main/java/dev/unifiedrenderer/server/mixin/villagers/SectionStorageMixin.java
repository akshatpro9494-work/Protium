package dev.unifiedrenderer.server.mixin.villagers;

import com.llamalad7.mixinextras.sugar.Local;
import dev.unifiedrenderer.server.SectionColumns;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Optional;

/** Fills the {@link SectionColumns}. The game only ever adds sections: all of a chunk when it is loaded, and one when its first record comes. */
@Mixin(value = SectionStorage.class, remap = false)
abstract class SectionStorageMixin<R> implements SectionColumns<R> {
    @Shadow @Final protected LevelHeightAccessor levelHeightAccessor;
    @Unique private Long2LongOpenHashMap unifiedRenderer$columns;

    @Shadow protected abstract Optional<R> get(long place);

    @Override public long unifiedRenderer$sections(int chunkX, int chunkZ) { return unifiedRenderer$columns == null ? UNKNOWN : unifiedRenderer$columns.get(ChunkPos.pack(chunkX, chunkZ)); }

    @Override public R unifiedRenderer$section(int chunkX, int sectionY, int chunkZ) { return get(SectionPos.asLong(chunkX, sectionY, chunkZ)).orElse(null); }

    @Inject(method = "unpackChunk(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/chunk/storage/SectionStorage$PackedChunk;)V", at = @At("RETURN"))
    private void unifiedRenderer$loaded(CallbackInfo info, @Local(argsOnly = true) ChunkPos chunk) {
        // More sections than bits, or one that would look like UNKNOWN: such a world is left to the game.
        if (levelHeightAccessor.getSectionsCount() >= Long.SIZE) return;
        long present = 0;
        for (int index = 0; index < levelHeightAccessor.getSectionsCount(); index++) {
            var section = get(SectionPos.asLong(chunk.x(), levelHeightAccessor.getSectionYFromSectionIndex(index), chunk.z()));
            if (section != null && section.isPresent()) present |= 1L << index;
        }
        if (unifiedRenderer$columns == null) {
            unifiedRenderer$columns = new Long2LongOpenHashMap();
            unifiedRenderer$columns.defaultReturnValue(UNKNOWN);
        }
        unifiedRenderer$columns.put(chunk.pack(), present);
    }

    @Inject(method = "getOrCreate", at = @At("RETURN"))
    private void unifiedRenderer$created(long place, CallbackInfoReturnable<R> info) {
        long present = unifiedRenderer$sections(SectionPos.x(place), SectionPos.z(place));
        if (present != UNKNOWN) unifiedRenderer$columns.put(ChunkPos.pack(SectionPos.x(place), SectionPos.z(place)), present | 1L << levelHeightAccessor.getSectionIndexFromSectionY(SectionPos.y(place)));
    }
}
