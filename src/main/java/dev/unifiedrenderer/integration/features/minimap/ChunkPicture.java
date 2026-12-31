package dev.unifiedrenderer.integration.features.minimap;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.MapColor;

/** Colors the ground of one chunk: each block as its texture looks from above, brighter where the ground rises to the south east and darker where it falls or water gets deep. */
final class ChunkPicture {
    /** How far the ground may lie above the player and still be the ground around them. */
    private static final int CLIMB = 24;
    private static final int SIDE = 16, BEFORE = 4, ROW = SIDE + BEFORE, WALL = Integer.MAX_VALUE, NOTHING = Integer.MIN_VALUE, DEEPEST = 12;
    private static final float FLAT = .92f, SLOPE = .06f, STEEPEST = .3f, DEPTH = .05f, INSIDE = .3f;

    private final ClientLevel level;
    private final BlockLooks looks;
    private final int around;
    private final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
    /** Whether a block was not known yet. */
    boolean open;

    /** @param around with a ceiling above: the height that the player is at. {@link Integer#MAX_VALUE} for what the sky sees */
    ChunkPicture(ClientLevel level, BlockLooks looks, int around) {
        this.level = level;
        this.looks = looks;
        this.around = around;
    }

    /**
     * @param north the chunk before it, for the slope of the first row, or null
     * @param west the same for the first column
     * @param corner the same for both
     * @return colors as ARGB, row by row; 0 where there is nothing
     */
    int[] paint(LevelChunk chunk, LevelChunk north, LevelChunk west, LevelChunk corner) {
        // Some more rows and columns before the first ones.
        var heights = new int[ROW * ROW];
        for (int z = 0; z < ROW; z++) for (int x = 0; x < ROW; x++) {
            var from = z < BEFORE ? x < BEFORE ? corner : north : x < BEFORE ? west : chunk;
            heights[z * ROW + x] = from == null ? NOTHING : ground(from, x - BEFORE & SIDE - 1, z - BEFORE & SIDE - 1);
        }
        var colors = new int[SIDE * SIDE];
        for (int z = 0; z < SIDE; z++) for (int x = 0; x < SIDE; x++) {
            int place = (z + BEFORE) * ROW + x + BEFORE, y = heights[place];
            boolean wall = y == WALL;
            if (wall) y = around;
            if (y < level.getMinY()) continue;
            at.set(chunk.getPos().getMinBlockX() + x, y, chunk.getPos().getMinBlockZ() + z);
            var state = chunk.getBlockState(at);
            if (state.isAir()) continue;
            var fluid = state.getFluidState();
            float light;
            if (wall) light = INSIDE;
            else if (!fluid.isEmpty()) {
                state = fluid.createLegacyBlock();
                light = FLAT - DEPTH * depth(chunk, y);
            } else light = FLAT + Math.clamp(slope(heights, place, ROW) + slope(heights, place, 1), -STEEPEST, STEEPEST);
            int color = looks.color(level, state, at.setY(y));
            if (color == 0) open = true;
            else colors[z * SIDE + x] = 0xFF000000 | part(color >> 16, light) << 16 | part(color >> 8, light) << 8 | part(color, light);
        }
        return colors;
    }

    private static int part(int color, float light) { return Math.min((int) ((color & 255) * light), 255); }
    /** How the land rises over some blocks, the near ones the most: a single step fades out softly and is no line around it. */
    private static float slope(int[] heights, int place, int step) {
        int sum = 0;
        for (int back = 1; back <= BEFORE; back++) sum += rise(heights[place], heights[place - back * step]);
        return sum * SLOPE / BEFORE;
    }

    private static int rise(int here, int before) { return before == NOTHING || before == WALL ? 0 : here - before; }

    private int depth(LevelChunk chunk, int y) {
        int depth = 0;
        while (depth < DEEPEST && y - depth > level.getMinY() && !chunk.getBlockState(at.setY(y - depth - 1)).getFluidState().isEmpty()) depth++;
        return depth;
    }

    private boolean seen(LevelChunk chunk) { return chunk.getBlockState(at).getMapColor(level, at) != MapColor.NONE; }

    /** The height of the ground, one below the world without any, and {@link #WALL} where the player's height is inside a wall. */
    private int ground(LevelChunk chunk, int x, int z) {
        int y = around;
        at.set(chunk.getPos().getMinBlockX() + x, y, chunk.getPos().getMinBlockZ() + z);
        if (around == Integer.MAX_VALUE) y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
        else if (seen(chunk)) {
            for (int up = 1; up <= CLIMB; up++) {
                at.setY(around + up);
                if (!seen(chunk)) return around + up - 1;
            }
            return WALL;
        }
        for (; y >= level.getMinY(); y--) {
            at.setY(y);
            if (seen(chunk)) break;
        }
        return y;
    }
}
