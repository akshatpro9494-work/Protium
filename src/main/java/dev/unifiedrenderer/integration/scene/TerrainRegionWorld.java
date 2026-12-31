package dev.unifiedrenderer.integration.scene;

import net.minecraft.client.multiplayer.ClientLevel;

/** Read-only accessor for the exact level captured by RenderSectionRegion. */
public interface TerrainRegionWorld {
    ClientLevel unifiedRenderer$terrainLevel();
}
