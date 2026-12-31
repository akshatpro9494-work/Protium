package dev.unifiedrenderer.server;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.Set;

/**
 * Which blocks an explosion destroys. The game sends 1,352 rays from the middle and looks at the world every 0.3 blocks, at the blocks near the middle
 * hundreds of times. Here each block is looked at once for all rays. Rays, random numbers and the order of the found blocks are those of the game.
 */
public final class BlastArea {
    private static final int RAYS = 16, SLOTS = 4096;
    private static final float STEP = 0.3F;

    private final ServerLevel level;
    private final Explosion explosion;
    private final ExplosionDamageCalculator rules;
    /** The blocks seen so far, by place. A blast wider than 16 blocks looks at some of them again. */
    private final Seen[] seen = new Seen[SLOTS];
    private final Set<BlockPos> hit = new HashSet<>();

    /** A block, and what it takes from a ray. */
    private static final class Seen {
        final BlockPos place;
        final BlockState state;
        final boolean inside;
        final float resistance;
        boolean hit;

        Seen(BlockPos place, BlockState state, boolean inside, float resistance) {
            this.place = place;
            this.state = state;
            this.inside = inside;
            this.resistance = resistance;
        }
    }

    public BlastArea(ServerLevel level, Explosion explosion, ExplosionDamageCalculator rules) {
        this.level = level;
        this.explosion = explosion;
        this.rules = rules;
    }

    /** Whether the rules are the game's own, which give the same answer for the same block however often they are asked. */
    public static boolean knows(ExplosionDamageCalculator rules) { return rules.getClass().getName().startsWith("net.minecraft."); }

    public Set<BlockPos> find(Vec3 middle, float radius) {
        for (int x = 0; x < RAYS; x++) for (int y = 0; y < RAYS; y++) for (int z = 0; z < RAYS; z++) {
            if (x != 0 && x != RAYS - 1 && y != 0 && y != RAYS - 1 && z != 0 && z != RAYS - 1) continue;
            double alongX = x / 15.0F * 2.0F - 1.0F, alongY = y / 15.0F * 2.0F - 1.0F, alongZ = z / 15.0F * 2.0F - 1.0F;
            double length = Math.sqrt(alongX * alongX + alongY * alongY + alongZ * alongZ);
            ray(middle, alongX / length, alongY / length, alongZ / length, radius * (0.7F + level.getRandom().nextFloat() * 0.6F));
        }
        return hit;
    }

    private void ray(Vec3 middle, double alongX, double alongY, double alongZ, float power) {
        double x = middle.x, y = middle.y, z = middle.z;
        Seen block = null;
        for (; power > 0; power -= STEP * 0.75F) {
            int blockX = Mth.floor(x), blockY = Mth.floor(y), blockZ = Mth.floor(z);
            if (block == null || block.place.getX() != blockX || block.place.getY() != blockY || block.place.getZ() != blockZ) block = look(blockX, blockY, blockZ);
            if (!block.inside) return;
            if (block.resistance != NOTHING) power -= (block.resistance + STEP) * STEP;
            if (power > 0 && !block.hit && rules.shouldBlockExplode(explosion, level, block.place, block.state, power)) {
                block.hit = true;
                hit.add(block.place);
            }
            x += alongX * 0.30000001192092896;
            y += alongY * 0.30000001192092896;
            z += alongZ * 0.30000001192092896;
        }
    }

    /** No block resists by less than nothing, so this stands for one that does not count. */
    private static final float NOTHING = Float.NEGATIVE_INFINITY;

    private Seen look(int x, int y, int z) {
        int slot = (x & 15) | (y & 15) << 4 | (z & 15) << 8;
        var known = seen[slot];
        if (known != null && known.place.getX() == x && known.place.getY() == y && known.place.getZ() == z) return known;
        var place = new BlockPos(x, y, z);
        var state = level.getBlockState(place);
        var fluid = level.getFluidState(place);
        boolean inside = level.isInWorldBounds(place);
        var made = new Seen(place, state, inside, inside ? rules.getBlockExplosionResistance(explosion, level, place, state, fluid).orElse(NOTHING) : NOTHING);
        return seen[slot] = made;
    }
}
