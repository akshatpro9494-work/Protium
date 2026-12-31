package dev.unifiedrenderer.server.mixin.chunks;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.server.ChunkTable;
import dev.unifiedrenderer.server.StoredData;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.SavedDataStorage;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Every block and fluid the server looks at asks for its chunk here first. */
@Mixin(value = ServerLevel.class, remap = false)
abstract class ServerLevelMixin extends Level {
    @Shadow @Final private ServerChunkCache chunkSource;
    @Unique private SavedData unifiedRenderer$border;
    @Unique private int unifiedRenderer$puts;

    private ServerLevelMixin(WritableLevelData data, ResourceKey<Level> key, RegistryAccess access, Holder<DimensionType> type, boolean client, boolean debug, long seed, int updates) {
        super(data, key, access, type, client, updates);
    }

    @Override public LevelChunk getChunk(int x, int z) {
        var chunk = chunkSource == null ? null : ((ChunkTable.Owner) chunkSource).unifiedRenderer$chunks().get(x, z);
        return chunk != null ? chunk : super.getChunk(x, z);
    }

    /** Whoever moves asks for the border of the world, and the game looks it up by name each time. */
    @WrapOperation(method = "getWorldBorder", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/storage/SavedDataStorage;computeIfAbsent(Lnet/minecraft/world/level/saveddata/SavedDataType;)Lnet/minecraft/world/level/saveddata/SavedData;"))
    private SavedData unifiedRenderer$border(SavedDataStorage storage, SavedDataType<?> type, Operation<SavedData> find) {
        if (unifiedRenderer$border == null || unifiedRenderer$puts != ((StoredData) storage).unifiedRenderer$puts()) {
            unifiedRenderer$border = find.call(storage, type);
            unifiedRenderer$puts = ((StoredData) storage).unifiedRenderer$puts();
        }
        return unifiedRenderer$border;
    }
}
