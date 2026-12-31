package dev.unifiedrenderer.integration.ui;

import dev.unifiedrenderer.integration.ShaderPacks;
import dev.unifiedrenderer.integration.VideoRoom;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractWidget;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/** A setting of the mod. */
final class SettingOption extends Option {
    private static final Set<Setting> OF_THE_PACK = EnumSet.of(Setting.SKY, Setting.SUN, Setting.MOON, Setting.STARS, Setting.DISTANCE_FOG, Setting.WORLD_FOG),
            OWN_CROSSHAIR = EnumSet.of(Setting.CROSSHAIR_SIZE, Setting.CROSSHAIR_THICKNESS, Setting.CROSSHAIR_GAP, Setting.CROSSHAIR_INVERTS, Setting.CROSSHAIR_COLOR);
    final Setting setting;

    SettingOption(Setting setting) {
        super(setting.page, setting.group, setting.label, setting.words + " " + String.join(" ", setting.isSwitch() ? List.of() : setting.values), setting == Setting.DISTANT ? setting.explanation + VideoRoom.suggestion() : setting.explanation);
        this.setting = setting;
    }

    @Override AbstractWidget control(int width, Runnable changed) {
        return switch (setting.kind.type()) {
            case SWITCH -> new Controls.Choice(width, label, () -> Controls.onOff(setting.on()), step -> {
                boolean on = !setting.on();
                if (setting == Setting.SHADERS) Features.switchShaders(on);
                else if (setting == Setting.CLEAR_SIGHT) Features.switchClearSight(on);
                else Settings.set(setting, Boolean.toString(on));
                changed.run();
            });
            case CHOICE -> choice(width, setting.values, changed);
            case NUMBER -> new Controls.Number(width, label, setting.kind, setting::number, number -> {
                Settings.set(setting, setting.kind.text(number));
                changed.run();
            });
            case COLOR -> new Controls.Color(width, label, setting::whole, () -> {
                var mc = Minecraft.getInstance();
                mc.gui.setScreen(new ColorScreen(mc.gui.screen(), label, setting));
            });
            case TEXT -> choice(width, packs(), changed);
        };
    }

    private AbstractWidget choice(int width, List<String> values, Runnable changed) {
        return new Controls.Choice(width, label, () -> setting.value().isEmpty() ? "none" : setting.value(), step -> {
            Settings.set(setting, values.get(Math.floorMod(values.indexOf(setting.value()) + step, values.size())));
            changed.run();
        });
    }

    private static List<String> packs() {
        var names = new ArrayList<String>();
        names.add("");
        names.addAll(ShaderPacks.names());
        // Also a pack that is gone: the player has to see what the game looks for.
        if (!names.contains(Setting.SHADER_PACK.value())) names.add(Setting.SHADER_PACK.value());
        return names;
    }

    @Override boolean changed() { return !setting.overridden() && !setting.value().equals(setting.standard); }

    @Override void reset() {
        if (setting == Setting.SHADERS) Features.switchShaders(true);
        else Settings.set(setting, setting.standard);
    }

    @Override String blocked() {
        if (setting.overridden()) return "A launch argument decides this.";
        if (OF_THE_PACK.contains(setting) && Features.packDraws()) return "The shader pack draws this in its own way. Its own options may change it.";
        if (OWN_CROSSHAIR.contains(setting) && Setting.CROSSHAIR.whole() == 0) return "For the crosshairs of the mod. Choose another shape first.";
        if (setting == Setting.CROSSHAIR_COLOR && Setting.CROSSHAIR_INVERTS.on()) return "The crosshair takes the opposite of the picture. Switch that off to choose a color.";
        return null;
    }

    /** Lists of names have their own lines. */
    @Override boolean shown() {
        return switch (setting) {
            case HIDDEN_PARTICLES, STILL_TEXTURES, RENDER_DISTANCE, SIMULATION_DISTANCE -> false;
            case DISTANT_FROM -> Setting.DISTANT.whole() == 1;
            default -> true;
        };
    }
}
