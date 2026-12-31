package dev.unifiedrenderer.integration.scene;

import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.Direction;

/**
 * A block face of Fabric's renderer, which replaces the game's own when Fabric API is installed. The names are those of its
 * quad class, which therefore implements this as it is, and the mod needs no Fabric API.
 */
public interface FabricQuad {
    float x(int vertex);
    float y(int vertex);
    float z(int vertex);
    float u(int vertex);
    float v(int vertex);
    int color(int vertex);
    int lightmap(int vertex);
    int tintIndex();
    Direction lightFace();
    Direction cullFace();
    Direction shadeDirectionOverride();
    ChunkSectionLayer chunkLayer();
}
