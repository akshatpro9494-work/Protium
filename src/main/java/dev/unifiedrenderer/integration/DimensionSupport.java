package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.integration.scene.SelectedSceneInputConfig;
import dev.unifiedrenderer.shader.runtime.PackDimension;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;

/** The only place that knows which programs of the pack draw a dimension. Used on the render thread only. */
final class DimensionSupport {
    /** What the pack says about the last dimension of a mod: null when it does not name it. */
    private static PackDimension named;
    private static ResourceKey<Level> namedKey;
    private static SelectedSceneInputConfig.Config namedBy;

    private DimensionSupport() {}

    /**
     * As in Iris, a dimension of a mod, a data pack or a server is drawn with the programs that the pack names for it. If the pack
     * does not know it, one with the sky of the End is drawn like the End and any other like the overworld. Euphoria Patches names
     * all: what it does not know is the overworld.
     */
    static PackDimension of(ClientLevel level) {
        var key = level.dimension();
        if (key == Level.OVERWORLD) return PackDimension.OVERWORLD;
        if (key == Level.NETHER) return PackDimension.NETHER;
        if (key == Level.END) return PackDimension.END;
        var config = SceneInputSession.current().orElse(null);
        if (key != namedKey || config != namedBy) {
            named = config == null ? null : PackDimension.named(key.identifier().toString(), config.dimensionProperties(),
                    config.environmentMacros().containsKey("EUPHORIA_PATCHES_MOD_INSTALLED")).orElse(null);
            namedKey = key;
            namedBy = config;
        }
        if (named != null) return named;
        return level.dimensionType().skybox() == DimensionType.Skybox.END ? PackDimension.END : PackDimension.OVERWORLD;
    }

    /** The dimension as the pack is to see it, everywhere in a frame. */
    static String id(ClientLevel level) { return of(level).id(); }
}
