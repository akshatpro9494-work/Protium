package dev.unifiedrenderer.server.mixin.villagers;

import com.mojang.serialization.Codec;
import dev.unifiedrenderer.server.PlaceWalk;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.ChunkIOErrorReporter;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/** Every search for a bed, workplace, meeting point, bee hive or portal begins here. */
@Mixin(value = PoiManager.class, remap = false)
abstract class PoiManagerMixin extends SectionStorage<PoiSection, PoiSection.Packed> implements PlaceWalk.Storage {
    private PoiManagerMixin(SimpleRegionStorage files, Codec<PoiSection.Packed> codec, Function<PoiSection, PoiSection.Packed> packer, BiFunction<PoiSection.Packed, Runnable, PoiSection> unpacker, Function<Runnable, PoiSection> factory, RegistryAccess access, ChunkIOErrorReporter reporter, LevelHeightAccessor heights) {
        super(files, codec, packer, unpacker, factory, access, reporter, heights);
    }

    @Override public LevelHeightAccessor unifiedRenderer$heights() { return levelHeightAccessor; }

    @Override public Object unifiedRenderer$load(int chunkX, int sectionY, int chunkZ) { return getOrLoad(SectionPos.asLong(chunkX, sectionY, chunkZ)).orElse(null); }

    @Inject(method = "getInSquare", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$walk(Predicate<Holder<PoiType>> kind, BlockPos center, int range, PoiManager.Occupancy occupancy, CallbackInfoReturnable<Stream<PoiRecord>> info) {
        info.setReturnValue(StreamSupport.stream(new PlaceWalk(this, kind, occupancy.getTest(), center, range), false));
    }
}
