package dev.unifiedrenderer.integration.far;

import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.Zoom;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.Minecraft;

/**
 * How far one sees, in chunks, and who shows it. Minecraft loads the world up to {@link #near}, as it always did; what lies
 * beyond comes from {@link FarTerrain}. Minecraft's own options never hold more than {@link #GAME}, so a game without this mod
 * simply goes on with that.
 */
public final class FarDistance {
    /** What Minecraft itself can load, and what the sliders reach with this mod. */
    public static final int GAME = 32, MOST = 96, MOST_SIMULATED = 64;
    /** A shader pack takes shadows from the game's sections, and they reach this far. */
    private static final int SHADOWS = 12;

    private FarDistance() {}

    /** What the player chose. */
    public static int chosen() { return Minecraft.getInstance().options.renderDistance().get(); }

    /** Only the world of a player on this computer can be read beyond what is loaded. In the Nether fog ends before that. */
    public static boolean possible() {
        var mc = Minecraft.getInstance();
        return Features.ACTIVE && (Setting.SHADERS.on() || Setting.PLAIN_TERRAIN.on()) && mc.hasSingleplayerServer() && mc.level != null && !mc.level.dimensionType().hasCeiling();
    }

    public static boolean simpler() { return Setting.DISTANT.whole() == 1; }

    /** What Minecraft loads and draws. */
    public static int near() { return possible() ? near(chosen()) : Math.min(chosen(), GAME); }

    /** The same for another choice, where {@link #possible}. */
    public static int near(int chosen) {
        return Math.min(chosen, !simpler() ? GAME : Math.min(GAME, Math.max(Setting.DISTANT_FROM.whole(), Setting.SHADERS.on() ? SHADOWS : 2)));
    }

    /** What is shown without zoom. */
    static int base() { return possible() ? chosen() : near(); }

    /** What is shown in the middle of the view: a zoom brings in what lies further away. */
    static double reach() {
        double zoom = Setting.ZOOM_MODE.whole() == 0 || !possible() ? 1 : Zoom.magnification();
        return zoom <= 1 ? base() : Math.max(base(), Math.min(MOST, base() * zoom));
    }

    /** How many blocks beside each other become one. */
    static int scale(double distance, double zoom, boolean zoomed) {
        if (zoomed && Setting.ZOOM_MODE.whole() == 2 || !simpler() && !(zoomed && distance > base())) return 1;
        int from = simpler() ? Setting.DISTANT_FROM.whole() : base();
        if (distance < from) return 1;
        return distance < Math.max(GAME, 2 * near()) * zoom ? 2 : 4;
    }

    /** How much simpler terrain is that far away without zoom, for a forecast. */
    public static int scale(int distance) { return scale(distance, 1, false); }

    /** From the game's options file, which holds no more than the game can do. */
    public static int read(Setting setting, int inFile) {
        int own = setting.whole();
        return inFile == GAME && own > GAME ? own : inFile;
    }

    /** @return what goes into the game's options file */
    public static int write(Setting setting, int chosen) {
        if (setting.whole() != chosen) {
            Settings.set(setting, Integer.toString(chosen));
            Settings.save();
        }
        return Math.min(chosen, GAME);
    }
}
