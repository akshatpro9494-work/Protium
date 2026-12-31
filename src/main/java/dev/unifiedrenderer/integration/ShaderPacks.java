package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.settings.Places;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.WholeFile;
import dev.unifiedrenderer.shader.menu.PackMenu;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.zip.CRC32C;

/**
 * The shader packs of the game folder and the one that is in use. Packs lie where players have always put them, and their options
 * in a file of the same name next to them, as other shader mods keep them.
 */
public final class ShaderPacks {
    /** A pack and the options that its programs are made with. */
    public record Selected(Path pack, Path options) {}

    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    /** The options in use, under a name that says what is in them: programs are compiled from the file long after it was chosen. */
    private static final String IN_USE = "pack-options";
    private static boolean tidied;

    private ShaderPacks() {}

    public static Path folder() { return Minecraft.getInstance().gameDirectory.toPath().resolve("shaderpacks"); }

    /** Names of what looks like a pack, without opening any. */
    public static List<String> names() {
        try (var files = Files.list(folder())) {
            return files.filter(ShaderPacks::looksLikePack).map(file -> file.getFileName().toString()).sorted(String.CASE_INSENSITIVE_ORDER).toList();
        } catch (IOException none) {
            return List.of();
        }
    }

    private static boolean looksLikePack(Path file) {
        return Files.isDirectory(file) ? Files.isDirectory(file.resolve("shaders")) : file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip");
    }

    /** The pack the player chose, whether or not shaders are on. A name that leads out of the folder counts as none. */
    public static Optional<Path> chosen() {
        String name = Setting.SHADER_PACK.value();
        if (name.isBlank()) return Optional.empty();
        try {
            var folder = folder().toAbsolutePath().normalize();
            var pack = folder.resolve(name).normalize();
            return folder.equals(pack.getParent()) ? Optional.of(pack) : Optional.empty();
        } catch (java.nio.file.InvalidPathException unusable) {
            return Optional.empty();
        }
    }

    public static Path optionsFile(Path pack) { return pack.resolveSibling(pack.getFileName() + ".txt"); }

    public static SavedShaderOptions options(Path pack) throws IOException {
        var file = optionsFile(pack);
        return Files.exists(file) ? SavedShaderOptions.read(file) : SavedShaderOptions.properties(java.util.Map.of());
    }

    public static void saveOptions(Path pack, SavedShaderOptions options) throws IOException { WholeFile.replace(optionsFile(pack), options.originalBytes()); }

    /** Pack and options that the renderer has to use, or nothing where the world has the game's own look. */
    public static Optional<Selected> selected() throws IOException {
        String pack = System.getProperty(SceneInputSession.PACK_PATH_PROPERTY), options = System.getProperty(SceneInputSession.SETTINGS_PATH_PROPERTY);
        if (pack != null || options != null) {
            if (pack == null || pack.isBlank() || options == null || options.isBlank())
                throw new IllegalArgumentException("Selected scene inputs require explicit scenePackPath/scenePackSettings paths");
            return Optional.of(new Selected(Path.of(pack), Path.of(options)));
        }
        if (!Setting.SHADERS.on()) return Optional.empty();
        var chosen = chosen();
        if (chosen.isEmpty()) return Optional.empty();
        if (!Files.exists(chosen.get())) throw new IOException("The shader pack " + chosen.get().getFileName() + " is no longer in the folder shaderpacks");
        return Optional.of(new Selected(chosen.get(), inUse(options(chosen.get()))));
    }

    /** The same pack with the options that it allows; for a file that an older version of the pack left. */
    public static Selected withoutInvalid(Selected selected) throws IOException {
        return new Selected(selected.pack(), inUse(PackMenu.read(selected.pack(), SavedShaderOptions.read(selected.options()), "en_us").saved()));
    }

    private static Path inUse(SavedShaderOptions options) throws IOException {
        var content = SavedShaderOptions.of(options.values()).originalBytes();
        var sum = new CRC32C();
        sum.update(content);
        var folder = Places.folder().resolve(IN_USE);
        var file = folder.resolve(HexFormat.of().toHexDigits(sum.getValue(), 8) + '-' + content.length + ".txt");
        tidy(folder);
        if (!Files.exists(file)) WholeFile.replace(file, SavedShaderOptions.properties(options.values()).originalBytes());
        return file;
    }

    /** What earlier starts of the game left. */
    private static void tidy(Path folder) {
        if (tidied) return;
        tidied = true;
        if (!Files.isDirectory(folder)) return;
        try (var files = Files.list(folder)) {
            for (var file : files.toList()) Files.deleteIfExists(file);
        } catch (IOException kept) {
            LOGGER.warn("Old copies of shader options could not be deleted: {}", kept.toString());
        }
    }
}
