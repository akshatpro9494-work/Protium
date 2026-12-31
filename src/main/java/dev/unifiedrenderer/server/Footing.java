package dev.unifiedrenderer.server;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

/**
 * The block a creature stands on. The game goes through all blocks its feet could touch and takes the nearest. If the one right below is a whole cube,
 * no other can be nearer, so one look is enough. Everything else is left to the game.
 */
public final class Footing {
    /** Nearer to the edge of the block than this, rounding could make a neighbour just as near. */
    private static final double EDGE = 0.001;

    private Footing() {}

    /** The block below, or null where the game has to search. */
    public static BlockPos below(Level level, Vec3 stands, AABB feet) {
        int x = Mth.floor(stands.x), y = Mth.floor(feet.minY), z = Mth.floor(stands.z);
        if (!surelyNearest(stands.x - x, stands.y - y, stands.z - z) || !feet.intersects(x, y, z, x + 1.0, y + 1.0, z + 1.0)) return null;
        if (!(level.getChunkForCollisions(x >> 4, z >> 4) instanceof LevelChunk chunk) || shape(chunk, x, y, z) != Shapes.block()) return null;
        // On top of the block the one above is as near as this one, and the game prefers it if it is in the way.
        if (stands.y - y > 1 - EDGE && shape(chunk, x, y + 1, z) != Shapes.empty()) return null;
        return new BlockPos(x, y, z);
    }

    /** Whether the block below is nearer than all others but the one above it, from where in the block somebody stands. */
    static boolean surelyNearest(double x, double y, double z) { return x > EDGE && x < 1 - EDGE && z > EDGE && z < 1 - EDGE && y > 1.0E-7 && y <= 1; }

    private static VoxelShape shape(LevelChunk chunk, int x, int y, int z) {
        int index = chunk.getSectionIndex(y);
        return index < 0 || index >= chunk.getSections().length ? null : ((FixedShape) chunk.getSections()[index].getBlockState(x & 15, y & 15, z & 15)).unifiedRenderer$fixedShape();
    }
}
