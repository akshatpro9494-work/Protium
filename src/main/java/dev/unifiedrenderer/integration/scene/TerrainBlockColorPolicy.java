package dev.unifiedrenderer.integration.scene;

import net.minecraft.world.level.block.Block;

/** Actual registration provenance; a custom tint source takes precedence over biome overrides. */
public interface TerrainBlockColorPolicy {
    boolean unifiedRenderer$tintProviderOverridden(Block actualBlock);
}
