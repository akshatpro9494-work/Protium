package dev.unifiedrenderer.server.mixin.randomticks;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.server.TickingSections;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Random ticks as the game makes them: the same places from the same random numbers, in the same order. But whether something ticks at a place is
 * known from {@link TickingSections}, without a look at the block.
 */
@Mixin(value = ServerLevel.class, remap = false)
abstract class ServerLevelMixin extends Level {
    @Unique private static final LevelChunkSection[] unifiedRenderer$DONE = {};

    private ServerLevelMixin(WritableLevelData data, ResourceKey<Level> key, RegistryAccess access, Holder<DimensionType> type, boolean client, boolean debug, long seed, int updates) {
        super(data, key, access, type, client, updates);
    }

    /** The game asks for the sections right before it goes through them. With its profiler running it does that itself, for its own measurement. */
    @WrapOperation(method = "tickChunk", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/LevelChunk;getSections()[Lnet/minecraft/world/level/chunk/LevelChunkSection;"))
    private LevelChunkSection[] unifiedRenderer$tick(LevelChunk chunk, Operation<LevelChunkSection[]> get, LevelChunk same, int speed) {
        var sections = get.call(chunk);
        var ticking = ((TickingSections.Chunk) chunk).unifiedRenderer$ticking();
        if (ticking == null || Profiler.get() != InactiveProfiler.INSTANCE) return sections;
        var self = (ServerLevel) (Object) this;
        for (int index = ticking.next(0); index >= 0; index = ticking.next(index + 1)) {
            var section = sections[index];
            var places = ticking.places(index, section);
            for (int turn = 0; turn < speed; turn++) {
                randValue = randValue * 3 + 1013904223;
                int drawn = randValue >> 2, x = drawn & 15, y = drawn >> 16 & 15, z = drawn >> 8 & 15, place = y << 8 | z << 4 | x;
                if ((places[place >> 6] & 1L << place) == 0) continue;
                var state = section.getBlockState(x, y, z);
                var position = new BlockPos(chunk.getPos().getMinBlockX() + x, SectionPos.sectionToBlockCoord(chunk.getSectionYFromSectionIndex(index)) + y, chunk.getPos().getMinBlockZ() + z);
                if (state.isRandomlyTicking()) state.randomTick(self, position, random);
                if (state.getFluidState().isRandomlyTicking()) state.getFluidState().randomTick(self, position, random);
            }
        }
        return unifiedRenderer$DONE;
    }
}
