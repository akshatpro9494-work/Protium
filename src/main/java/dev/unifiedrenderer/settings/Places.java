package dev.unifiedrenderer.settings;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.LoggerFactory;

/** Where the mod keeps its files. What earlier builds kept under the project's old name is taken over once. */
public final class Places {
    private static final String NAME = "protium", OLD = "unified-renderer";

    private static final class Folder {
        private static final Path PATH = named(FabricLoader.getInstance().getGameDir(), "");
    }

    private Places() {}

    /** A file in the game's folder for settings: {@code .properties} is the mod's own settings file. */
    public static Path config(String ending) { return named(FabricLoader.getInstance().getConfigDir(), ending); }

    /** The mod's folder in the game's folder, for what it can make again and for the options of the packs. */
    public static Path folder() { return Folder.PATH; }

    /** A folder of its own beside {@link #folder()}, for what the player opens. */
    public static Path folder(String ending) { return named(FabricLoader.getInstance().getGameDir(), ending); }

    static synchronized Path named(Path parent, String ending) {
        Path now = parent.resolve(NAME + ending), old = parent.resolve(OLD + ending);
        if (!Files.exists(now) && Files.exists(old)) {
            try { Files.move(old, now); }
            catch (IOException stays) { LoggerFactory.getLogger(NAME).warn("{} could not be renamed to {}", old, now.getFileName(), stays); }
        }
        return now;
    }
}
