package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.integration.inputs.LegacyShadowCulling;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.core.BlockPos;

/**
 * Which terrain can be drawn soon: what the game's search for visible sections reaches in any direction, wherever the player
 * looks, and what can cast a shadow. At 32 chunks about a third of all terrain is neither.
 */
final class TerrainReach {
    /** Further than a player gets while a section loads. */
    private static final int MARGIN_BLOCKS = 48;
    private static LegacyShadowCulling culling;
    /** Lets a test store what the camera only has to turn to. */
    private static boolean onlyDrawn;

    private TerrainReach() {}

    /** The shadows of the current frame. */
    static void casting(LegacyShadowCulling now) { culling = now; }

    /** Test only. */
    static void onlyDrawn(boolean now) { onlyDrawn = now; }

    static boolean soon(int sectionX, int sectionY, int sectionZ) {
        if (onlyDrawn) return false;
        var levels = Minecraft.getInstance().levelRenderer;
        if (culling == null || levels == null || levels.viewArea() == null) return true;
        int x = (sectionX << 4) + 8, y = (sectionY << 4) + 8, z = (sectionZ << 4) + 8;
        if (culling.near(x, z, MARGIN_BLOCKS)) return true;
        // The search grows from section to section, so the neighbours tell a step ahead.
        return found(levels, x, y, z) || found(levels, x - 16, y, z) || found(levels, x + 16, y, z) || found(levels, x, y - 16, z)
                || found(levels, x, y + 16, z) || found(levels, x, y, z - 16) || found(levels, x, y, z + 16);
    }

    private static boolean found(LevelRenderer levels, int x, int y, int z) {
        var section = levels.viewArea().getRenderSectionAt(new BlockPos(x, y, z));
        return section != null && levels.sectionOcclusionGraph().getNode(section) != null;
    }
}
