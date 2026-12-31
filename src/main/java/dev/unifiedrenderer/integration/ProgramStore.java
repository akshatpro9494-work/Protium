package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.settings.Places;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.PlainData;
import dev.unifiedrenderer.shader.runtime.TracedReflections;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.zip.CRC32C;

/**
 * The compiled programs of the last packs and settings, one file each, so that the next start of the game does not compile them
 * again. A file is named after everything its programs were made from, the build of this mod included: a file that is found fits.
 */
final class ProgramStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    private static final long MAGIC = 0x3147_5250_5255L; // "URPRG1"
    private static final int KEPT = 24;
    private static final String END = ".programs";

    private final Path folder;
    private final String build;

    /** @param build changes with every version of the mod and its switches */
    ProgramStore(Path folder, String build) {
        this.folder = folder;
        this.build = build;
    }

    private static ProgramStore ofGame;

    /** Next to the driver's own store. */
    static synchronized ProgramStore ofGame() throws IOException {
        if (ofGame == null) {
            var switches = new TreeMap<String, String>();
            for (var name : System.getProperties().stringPropertyNames()) if (name.startsWith("unifiedrenderer.")) switches.put(name, System.getProperty(name));
            var mod = new StringBuilder();
            for (var part : FabricLoader.getInstance().getModContainer("protium").orElseThrow().getOrigin().getPaths())
                // Classes in a folder may change at any time.
                mod.append(Files.isRegularFile(part) ? PackPrepareProgram.hash(Files.readAllBytes(part)) : UUID.randomUUID().toString());
            ofGame = new ProgramStore(Places.folder().resolve("shaders"),
                    mod + " " + TracedReflections.active() + ' ' + switches);
        }
        return ofGame;
    }

    private Path file(String key) { return folder.resolve(PackPrepareProgram.hash((build + ' ' + key).getBytes(StandardCharsets.UTF_8)) + END); }

    /** The pieces by their names, or nothing. */
    Map<String, Object> read(String key) {
        var file = file(key);
        var pieces = new HashMap<String, Object>();
        try {
            if (!Files.isRegularFile(file)) return pieces;
            byte[] bytes = Files.readAllBytes(file);
            var in = new DataInputStream(new ByteArrayInputStream(bytes));
            if (in.readLong() != MAGIC || in.readLong() != checksum(bytes, 16)) throw new IOException("Damaged data");
            var reader = new PlainData.Reader(in);
            for (int left = in.readInt(); left > 0; left--) {
                var name = (String) reader.read();
                pieces.put(name, reader.read());
            }
            // The oldest ones go first.
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
            return pieces;
        } catch (IOException | RuntimeException damaged) {
            LOGGER.warn("Stored shaders could not be read and are compiled again", damaged);
            return new HashMap<>();
        }
    }

    void write(String key, Map<String, Object> pieces) {
        try {
            var bytes = new ByteArrayOutputStream(16 << 20);
            var out = new DataOutputStream(bytes);
            var writer = new PlainData.Writer(out);
            out.writeInt(pieces.size());
            for (var piece : new TreeMap<>(pieces).entrySet()) {
                writer.write(piece.getKey());
                writer.write(piece.getValue());
            }
            byte[] data = bytes.toByteArray();
            Files.createDirectories(folder);
            var file = file(key);
            var part = Files.createTempFile(folder, "new", ".part");
            try (var to = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(part)))) {
                to.writeLong(MAGIC);
                to.writeLong(checksum(data, 0));
                to.write(data);
            }
            // Whole or not at all.
            Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
            tidy();
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("The compiled shaders could not be stored; the next start compiles them again", failure);
        }
    }

    private void tidy() throws IOException {
        List<Path> files = new ArrayList<>();
        try (var found = Files.newDirectoryStream(folder, "*" + END)) { found.forEach(files::add); }
        var times = new HashMap<Path, Long>();
        for (var file : files) times.put(file, Files.getLastModifiedTime(file).toMillis());
        files.sort(Comparator.comparing(times::get));
        for (int i = 0; i < files.size() - KEPT; i++) Files.deleteIfExists(files.get(i));
        // What a game that ended in between left behind.
        try (var found = Files.newDirectoryStream(folder, "*.part")) {
            for (var part : found) if (Files.getLastModifiedTime(part).toMillis() < System.currentTimeMillis() - 3_600_000) Files.deleteIfExists(part);
        }
    }

    private static long checksum(byte[] data, int from) {
        var sum = new CRC32C();
        sum.update(data, from, data.length - from);
        return sum.getValue();
    }
}
