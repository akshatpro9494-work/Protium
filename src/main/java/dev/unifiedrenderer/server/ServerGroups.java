package dev.unifiedrenderer.server;

import dev.unifiedrenderer.OptionalMixins;
import net.fabricmc.loader.api.FabricLoader;

/**
 * Decides which parts of the faster game server are used. A group is a package below {@code server.mixin}; {@code -Dunifiedrenderer.server.<group>=false}
 * switches it off and {@code -Dunifiedrenderer.server=false} all of them, and then the game's own code runs untouched. Where Lithium is installed it does this work.
 */
public final class ServerGroups extends OptionalMixins {
    private static final String PROPERTY = "unifiedrenderer.server";
    /** What several groups need. Changes nothing by itself and has no switch. */
    private static final String SHARED = "shared";
    private static final boolean ON = !FabricLoader.getInstance().isModLoaded("lithium") && dev.unifiedrenderer.settings.Setting.SERVER.on();

    private String mixins;

    private static boolean on(String property) { return !"false".equals(System.getProperty(property)); }

    @Override public void onLoad(String mixinPackage) { mixins = mixinPackage + "."; }

    @Override protected boolean wanted(String mixin) {
        var group = mixin.substring(mixins.length(), mixin.indexOf('.', mixins.length()));
        return ON && (group.equals(SHARED) || on(PROPERTY + "." + group));
    }
}
