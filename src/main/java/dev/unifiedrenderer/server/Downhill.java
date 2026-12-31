package dev.unifiedrenderer.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;

/**
 * How far a fluid has to flow until it can fall. The game follows every way it could take and comes to the same places again and again; here all places
 * are reached step by step, each once. That finds the same distance: no shortest way comes to a place twice.
 */
public final class Downhill {
    /** What the game answers where there is no hole near. */
    public static final int NONE = 1000;
    /** In more steps than this a way could lead around the start and back over the place the search came from, which the game allows. */
    public static final int MOST = 4;

    /** The blocks around, as the game remembers them during one search. */
    public interface Blocks {
        BlockState getBlockState(BlockPos place);
        boolean isHole(BlockPos place);
    }

    public interface Rule { boolean passes(BlockPos from, BlockState state, Direction side, BlockPos to, BlockState next); }

    private static final int WIDTH = 2 * MOST + 1;

    private Downhill() {}

    /** Steps from the start, which is no hole itself, to the nearest one, not going to the side the fluid came from. */
    public static int distance(Blocks blocks, Rule rule, BlockPos start, BlockState state, Direction from, int most) {
        var places = new BlockPos[WIDTH * WIDTH];
        var states = new BlockState[WIDTH * WIDTH];
        var seen = new boolean[WIDTH * WIDTH];
        places[0] = start;
        states[0] = state;
        seen[seen.length / 2] = true;
        for (int step = 1, done = 0, end = 1; step <= most && done < end; step++) {
            int last = end;
            for (; done < last; done++) for (var side : Direction.Plane.HORIZONTAL) {
                if (done == 0 && side == from) continue;
                var next = places[done].relative(side);
                int slot = (next.getZ() - start.getZ() + MOST) * WIDTH + next.getX() - start.getX() + MOST;
                if (seen[slot]) continue;
                var found = blocks.getBlockState(next);
                if (!rule.passes(places[done], states[done], side, next, found)) continue;
                if (blocks.isHole(next)) return step;
                seen[slot] = true;
                places[end] = next;
                states[end++] = found;
            }
        }
        return NONE;
    }
}
