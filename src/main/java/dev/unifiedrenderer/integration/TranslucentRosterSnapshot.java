package dev.unifiedrenderer.integration;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only diagnostics for the same section coordinates in both renderers. */
public final class TranslucentRosterSnapshot {
    public static final int LOADED = 1, NONEMPTY = 2, TRACKED = 4, BUILT = 8, VISIBLE = 16, TRANSLUCENT = 32;

    @FunctionalInterface
    public interface RendererState {
        int at(int x, int y, int z);
    }

    private TranslucentRosterSnapshot() {}

    public static Map<String, Object> capture(ClientLevel world, double cameraX, double cameraZ, int renderDistance,
                                               RendererState renderer) {
        int cx = Math.floorDiv((int) Math.floor(cameraX), 16);
        int cz = Math.floorDiv((int) Math.floor(cameraZ), 16);
        int radius = renderDistance + 3;
        int low = world.getMinSectionY(), high = world.getMaxSectionY();
        var sections = new LinkedHashMap<String, Integer>();
        for (int x = cx - radius; x <= cx + radius; x++) {
            for (int z = cz - radius; z <= cz + radius; z++) {
                var chunk = world.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false);
                for (int y = low; y <= high; y++) {
                    int state = renderer.at(x, y, z);
                    if (chunk != null) {
                        state |= LOADED;
                        if (!chunk.getSections()[world.getSectionIndexFromSectionY(y)].hasOnlyAir()) state |= NONEMPTY;
                    }
                    if (state != 0) sections.put(ShadowRasterSectionRoster.key("TRANSLUCENT", x, y, z), state);
                }
            }
        }
        return Map.of("bounds", List.of(cx - radius, low, cz - radius, cx + radius, high, cz + radius),
                "flags", Map.of("loaded", LOADED, "nonempty", NONEMPTY, "tracked", TRACKED, "built", BUILT,
                        "visible", VISIBLE, "translucent", TRANSLUCENT), "sections", sections);
    }
}
