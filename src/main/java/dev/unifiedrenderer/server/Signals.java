package dev.unifiedrenderer.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;

/**
 * Answers how strongly a place is powered, as the game does and in the same order. One such question looks at up to 36 blocks close together, so the
 * section is found once and not for every block, and blocks that can give no signal are not asked for one.
 */
public final class Signals {
    /** A world with its own reader. Null where the game has to answer itself. */
    public interface Owner { Signals unifiedRenderer$signals(); }

    /** A state of a block that knows what it can do with redstone. */
    public interface State {
        boolean unifiedRenderer$givesSignal();
        boolean unifiedRenderer$conducts(BlockGetter level, int x, int y, int z);
        /** The power of a wire. */
        int unifiedRenderer$power();
    }

    public interface Wire { void unifiedRenderer$setSignals(boolean signals); }

    /** Kinds of blocks that say themselves which signal they give. All others give none. */
    public static final ClassValue<Boolean> GIVES = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            try {
                for (var kind = type; kind != BlockBehaviour.class; kind = kind.getSuperclass()) if (has(kind, "getSignal", BlockState.class, BlockGetter.class, BlockPos.class, Direction.class)
                        || has(kind, "getDirectSignal", BlockState.class, BlockGetter.class, BlockPos.class, Direction.class) || has(kind, "ownSignal", BlockState.class, BlockGetter.class, BlockPos.class)) return true;
                return false;
            } catch (LinkageError unknown) {
                return true;
            }
        }

        private static boolean has(Class<?> kind, String method, Class<?>... arguments) {
            try {
                kind.getDeclaredMethod(method, arguments);
                return true;
            } catch (NoSuchMethodException none) {
                return false;
            }
        }
    };

    private static final int MOST = 15;
    private static final Direction[] ALL = Direction.values();

    private final Level level;
    private final SectionReader reader = new SectionReader();
    private int sectionX, sectionY, sectionZ;
    /** What every place of the section holds, where that is one kind of air. */
    private BlockState everywhere;
    private boolean entered;

    public Signals(Level level) { this.level = level; }

    /** {@code SignalGetter.getSignal} */
    public int signal(BlockPos place, Direction side) {
        entered = false;
        return signal(place.getX(), place.getY(), place.getZ(), side);
    }

    /** {@code SignalGetter.getDirectSignalTo} */
    public int directSignalTo(BlockPos place) {
        entered = false;
        return directSignalTo(place.getX(), place.getY(), place.getZ());
    }

    /** {@code SignalGetter.hasNeighborSignal} */
    public boolean hasNeighborSignal(BlockPos place) {
        entered = false;
        for (var side : ALL) if (signal(place.getX() + side.getStepX(), place.getY() + side.getStepY(), place.getZ() + side.getStepZ(), side) > 0) return true;
        return false;
    }

    /** {@code SignalGetter.getBestNeighborSignal} */
    public int bestNeighborSignal(BlockPos place) {
        entered = false;
        return bestNeighborSignal(place.getX(), place.getY(), place.getZ());
    }

    /** {@code DefaultRedstoneWireEvaluator.calculateTargetStrength}: what a wire at this place should carry. */
    public int wirePower(BlockPos place, RedstoneWireBlock wire) {
        entered = false;
        int x = place.getX(), y = place.getY(), z = place.getZ();
        ((Wire) wire).unifiedRenderer$setSignals(false);
        int power = bestNeighborSignal(x, y, z);
        ((Wire) wire).unifiedRenderer$setSignals(true);
        if (power == MOST) return power;
        boolean covered = conducts(x, y + 1, z);
        int carried = 0;
        for (var side : Direction.Plane.HORIZONTAL) {
            int besideX = x + side.getStepX(), besideZ = z + side.getStepZ();
            var beside = at(besideX, y, besideZ);
            carried = Math.max(carried, carried(beside, wire));
            if (!((State) beside).unifiedRenderer$conducts(level, besideX, y, besideZ)) carried = Math.max(carried, carried(at(besideX, y - 1, besideZ), wire));
            else if (!covered) carried = Math.max(carried, carried(at(besideX, y + 1, besideZ), wire));
        }
        return Math.max(power, carried - 1);
    }

    private static int carried(BlockState state, RedstoneWireBlock wire) { return state.is(wire) ? ((State) state).unifiedRenderer$power() : 0; }

    private int bestNeighborSignal(int x, int y, int z) {
        int best = 0;
        for (var side : ALL) {
            int signal = signal(x + side.getStepX(), y + side.getStepY(), z + side.getStepZ(), side);
            if (signal >= MOST) return MOST;
            if (signal > best) best = signal;
        }
        return best;
    }

    private int signal(int x, int y, int z, Direction side) {
        var state = at(x, y, z);
        int signal = ((State) state).unifiedRenderer$givesSignal() ? state.getSignal(level, new BlockPos(x, y, z), side) : 0;
        return ((State) state).unifiedRenderer$conducts(level, x, y, z) ? Math.max(signal, directSignalTo(x, y, z)) : signal;
    }

    private int directSignalTo(int x, int y, int z) {
        int best = 0;
        for (var side : ALL) {
            int besideX = x + side.getStepX(), besideY = y + side.getStepY(), besideZ = z + side.getStepZ();
            var state = at(besideX, besideY, besideZ);
            if (!((State) state).unifiedRenderer$givesSignal()) continue;
            best = Math.max(best, state.getDirectSignal(level, new BlockPos(besideX, besideY, besideZ), side));
            if (best >= MOST) return best;
        }
        return best;
    }

    private boolean conducts(int x, int y, int z) { return ((State) at(x, y, z)).unifiedRenderer$conducts(level, x, y, z); }

    private BlockState at(int x, int y, int z) {
        if (!entered || x >> 4 != sectionX || y >> 4 != sectionY || z >> 4 != sectionZ) enter(x >> 4, y >> 4, z >> 4);
        return everywhere != null ? everywhere : reader.at(x, y, z);
    }

    private void enter(int x, int y, int z) {
        sectionX = x;
        sectionY = y;
        sectionZ = z;
        everywhere = Blocks.VOID_AIR.defaultBlockState();
        entered = true;
        if (level.isOutsideBuildHeight(SectionPos.sectionToBlockCoord(y)) || !ChunkPos.isValid(x, z)) return;
        var section = level.getChunk(x, z).getSections()[level.getSectionIndexFromSectionY(y)];
        everywhere = section.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : null;
        if (everywhere == null) reader.open(section);
    }
}
