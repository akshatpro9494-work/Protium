package dev.unifiedrenderer.server;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** A section of a chunk that knows whether it has blocks which reach out of their own place, such as fences and moving pistons. */
public interface LargeShapes {
    boolean unifiedRenderer$hasLarge();

    static boolean isLarge(BlockState state) { return state.hasLargeCollisionShape() || state.is(Blocks.MOVING_PISTON); }
}
