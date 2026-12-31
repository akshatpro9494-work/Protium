package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.OptionalMixins;
import net.fabricmc.loader.api.FabricLoader;

/** Leaves out the hooks into Fabric's renderer where Fabric API is not installed; the loader would warn about each missing class. */
public final class FabricMixins extends OptionalMixins {
    private static final boolean PRESENT = FabricLoader.getInstance().isModLoaded("fabric-renderer-api-v1");

    @Override protected boolean wanted(String mixin) { return PRESENT; }
}
