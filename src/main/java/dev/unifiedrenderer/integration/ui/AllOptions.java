package dev.unifiedrenderer.integration.ui;

import dev.unifiedrenderer.game.Desktop;
import dev.unifiedrenderer.settings.Places;
import dev.unifiedrenderer.integration.PlayerNotice;
import dev.unifiedrenderer.integration.ShaderPacks;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.WorldView;
import dev.unifiedrenderer.integration.features.performance.Benchmark;
import dev.unifiedrenderer.integration.features.performance.Performance;
import dev.unifiedrenderer.settings.Page;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.shader.menu.PackMenu;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.debug.DebugScreenEntries;
import net.minecraft.client.gui.components.debug.DebugScreenEntryStatus;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.resources.Identifier;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Every line of the settings, in its order. */
final class AllOptions {
    private AllOptions() {}

    static List<Option> list(Screen screen) {
        var mc = Minecraft.getInstance();
        var all = new ArrayList<Option>();
        for (var setting : Setting.values()) {
            var option = new SettingOption(setting);
            if (option.shown()) all.add(option);
            switch (setting) {
                case SHADER_PACK -> {
                    all.add(new Option.Action(Page.SHADERS, "Shader pack", "Options of the shader pack", "settings profile quality shadows water", "What the shader pack itself offers.",
                            "Open...", () -> openPack(screen), () -> ShaderPacks.chosen().filter(Files::exists).isPresent() ? null : "No shader pack is chosen."));
                    all.add(new Option.Action(Page.SHADERS, "Shader pack", "Folder of the shader packs", "directory install add", "Put shader packs there, as a folder or a ZIP file.", "Open...", () -> openFolder(ShaderPacks.folder()), () -> null));
                }
                case STARS -> all.add(new Option.Game<>(Page.WORLD, "Sky and weather", "Clouds", "sky weather", "The same option as in Minecraft's video settings.", mc.options.cloudStatus(),
                        List.of(CloudStatus.OFF, CloudStatus.FAST, CloudStatus.FANCY), CloudStatus.FANCY, status -> status.caption().getString()));
                case HIDDEN_PARTICLES -> { for (String name : WorldView.particles()) all.add(named(Page.WORLD, "Particles", name, "particle effect", WorldView.HIDDEN_PARTICLES)); }
                case STILL_TEXTURES -> { for (String name : WorldView.movingTextures()) all.add(named(Page.WORLD, "Moving textures", name, "animation animated texture", WorldView.STILL_TEXTURES)); }
                case CLEAR_SIGHT -> {
                    all.add(debug(mc, "Coordinates", "position xyz f3", "Always shows where you are, without the F3 screen. Stays hidden where a server hides it.", DebugScreenEntries.PLAYER_POSITION));
                    all.add(debug(mc, "Chunk boundaries", "chunk borders grid f3 g", "Lines around the chunk you are in. The same as F3 + G.", DebugScreenEntries.CHUNK_BORDERS));
                    all.add(debug(mc, "Hitboxes", "entity box f3 b", "Boxes around creatures and things. The same as F3 + B. Some servers do not allow it.", DebugScreenEntries.ENTITY_HITBOXES));
                    all.add(new Option.Action(Page.PLAY, "Keys", "Keys of the mod", "controls bindings hotkey keyboard", "They stand among the game's own keys, under Miscellaneous.", "Open...",
                            () -> mc.gui.setScreen(new KeyBindsScreen(screen, mc.options)), () -> Features.ACTIVE ? null : "Turn on Protium and restart first."));
                }
                case PERFORMANCE_BENCHMARK -> {
                    all.add(new Option.Action(Page.PERFORMANCE, "Benchmark", "Benchmark", "measure test fps record result", "Goes back to the game and measures from there. The result is saved as a text file.", "Start", () -> {
                        Performance.measure();
                        screen.onClose();
                        mc.gui.setScreen(null);
                    }, () -> !Features.ACTIVE ? "Turn on Protium and restart first." : mc.level == null ? "Open a world first." : null));
                    all.add(new Option.Action(Page.PERFORMANCE, "Benchmark", "Saved results", "folder files benchmark", "One text file for each benchmark.", "Open...", () -> openFolder(Places.folder(Benchmark.FOLDER)), () -> null));
                }
                default -> {}
            }
        }
        return all;
    }

    /** The game keeps this itself, so its own keys and this switch always agree. */
    private static Option debug(Minecraft mc, String label, String words, String explanation, net.minecraft.resources.ResourceKey<net.minecraft.client.gui.components.debug.DebugScreenEntry> entry) {
        return new Option.Switch(Page.PLAY, "World display", label, words, explanation, false, () -> mc.debugEntries.getStatus(entry) == DebugScreenEntryStatus.ALWAYS_ON,
                on -> mc.debugEntries.setStatus(entry, on ? DebugScreenEntryStatus.ALWAYS_ON : entry == DebugScreenEntries.PLAYER_POSITION ? DebugScreenEntryStatus.IN_OVERLAY : DebugScreenEntryStatus.NEVER));
    }

    private static Option named(Page page, String group, String name, String words, Features.Names hidden) {
        return new Option.Switch(page, group, readable(name), words + " " + name.replace('_', ' ').replace(':', ' ').replace('/', ' '), name, true, () -> !hidden.contains(name), on -> hidden.set(name, !on));
    }

    /** "minecraft:block/water_still" is "Water still". */
    static String readable(String name) {
        String last = name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf(':')) + 1).replace('_', ' ');
        return last.isEmpty() ? name : last.substring(0, 1).toUpperCase(Locale.ROOT) + last.substring(1);
    }

    private static void openFolder(Path folder) {
        try {
            Files.createDirectories(folder);
            Desktop.open(folder);
        } catch (IOException failure) {
            LoggerFactory.getLogger("protium").warn("The folder {} cannot be made", folder, failure);
        }
    }

    private static void openPack(Screen screen) {
        var mc = Minecraft.getInstance();
        var pack = ShaderPacks.chosen().orElseThrow();
        try {
            mc.gui.setScreen(new PackOptionsScreen(screen, pack, PackMenu.read(pack, ShaderPacks.options(pack), mc.getLanguageManager().getSelected()), ""));
        } catch (IOException | IllegalArgumentException unreadable) {
            LoggerFactory.getLogger("protium").warn("The options of {} cannot be read", pack, unreadable);
            PlayerNotice.show("The options of this shader pack cannot be read. The log says why.");
        }
    }
}
