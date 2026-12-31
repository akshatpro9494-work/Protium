package dev.unifiedrenderer.integration.features;

import dev.unifiedrenderer.integration.LiveWorldRenderer;
import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;

import java.util.Set;

/** The switches of the small helpers. All of them rest while the mod does not draw: then the game is as without it. */
public final class Features {
    public static final boolean ACTIVE = RenderMode.CURRENT == RenderMode.PLAY;

    private Features() {}

    public static boolean on(Setting setting) { return ACTIVE && setting.on(); }

    /** Whether something that the player usually sees is switched off. */
    public static boolean hides(Setting setting) { return ACTIVE && !setting.on(); }

    /** The same for what a shader pack draws in its own way. */
    public static boolean hidesWithoutPack(Setting setting) { return ACTIVE && !setting.on() && !packDraws(); }

    public static boolean packDraws() { return Setting.SHADERS.on() && SceneInputSession.current().isPresent(); }

    /** Shaders and Clear Sight exclude each other. Applies the change at once; the caller saves. */
    public static void switchShaders(boolean on) {
        Settings.set(Setting.SHADERS, Boolean.toString(on));
        if (on) Settings.set(Setting.CLEAR_SIGHT, "false");
    }

    public static void switchClearSight(boolean on) {
        Settings.set(Setting.CLEAR_SIGHT, Boolean.toString(on));
        if (on) Settings.set(Setting.SHADERS, "false");
    }

    /** Names in a setting that holds several, made again only after a change. Render thread only. */
    public static final class Names {
        private final Setting setting;
        private int seen = -1;
        private Set<String> names = Set.of();

        public Names(Setting setting) { this.setting = setting; }

        public boolean contains(String name) {
            if (seen != Settings.changes()) {
                seen = Settings.changes();
                String text = setting.value();
                names = text.isEmpty() ? Set.of() : Set.of(java.util.Arrays.stream(text.split(",")).map(String::strip).distinct().toArray(String[]::new));
            }
            return ACTIVE && !names.isEmpty() && names.contains(name);
        }

        public void set(String name, boolean contained) {
            var changed = new java.util.TreeSet<String>();
            for (String old : setting.value().split(",")) if (!old.isBlank()) changed.add(old.strip());
            if (contained) changed.add(name);
            else changed.remove(name);
            Settings.set(setting, String.join(",", changed));
        }
    }

    /** What a key does while playing: applies and keeps it. */
    static void applied(boolean shadersBefore) {
        Settings.save();
        if (shadersBefore != Setting.SHADERS.on()) LiveWorldRenderer.packChanged();
    }
}
