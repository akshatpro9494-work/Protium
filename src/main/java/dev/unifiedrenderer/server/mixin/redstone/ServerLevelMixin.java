package dev.unifiedrenderer.server.mixin.redstone;

import dev.unifiedrenderer.server.Signals;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Answers questions about redstone with {@link Signals}. Only on the thread of the server and not in the world of all blocks, which has no real ones. */
@Mixin(value = ServerLevel.class, remap = false)
abstract class ServerLevelMixin extends Level implements Signals.Owner {
    @Unique private Signals unifiedRenderer$signals;

    private ServerLevelMixin(WritableLevelData data, ResourceKey<Level> key, RegistryAccess access, Holder<DimensionType> type, boolean client, boolean debug, long seed, int updates) {
        super(data, key, access, type, client, updates);
    }

    @Override public Signals unifiedRenderer$signals() {
        if (!((ServerLevel) (Object) this).getServer().isSameThread()) return null;
        return unifiedRenderer$signals == null ? unifiedRenderer$signals = new Signals(this) : unifiedRenderer$signals;
    }

    @Override public int getSignal(BlockPos place, Direction side) {
        var signals = unifiedRenderer$signals();
        return signals == null ? super.getSignal(place, side) : signals.signal(place, side);
    }

    @Override public int getDirectSignalTo(BlockPos place) {
        var signals = unifiedRenderer$signals();
        return signals == null ? super.getDirectSignalTo(place) : signals.directSignalTo(place);
    }

    @Override public boolean hasNeighborSignal(BlockPos place) {
        var signals = unifiedRenderer$signals();
        return signals == null ? super.hasNeighborSignal(place) : signals.hasNeighborSignal(place);
    }

    @Override public int getBestNeighborSignal(BlockPos place) {
        var signals = unifiedRenderer$signals();
        return signals == null ? super.getBestNeighborSignal(place) : signals.bestNeighborSignal(place);
    }
}
