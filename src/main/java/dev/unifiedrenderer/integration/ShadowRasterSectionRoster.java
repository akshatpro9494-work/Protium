package dev.unifiedrenderer.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** Section identities and nonempty native command counts for the isolated raster harness. */
public final class ShadowRasterSectionRoster {
    public static final int TRACE_LEFT = 928, TRACE_BOTTOM = 160, TRACE_SIZE = 64;
    public static final String FILTER_FILE = "shadow-raster-sections.txt";
    public static final String TRACE_FILE = "shadow-raster-trace.txt";
    private static final String KEY = "(?:SOLID|CUTOUT|TRANSLUCENT)(?::-?(?:0|[1-9][0-9]{0,6})){3}";

    public record Submission(String key, int indexCount, int commandCount) {
        public Submission {
            if (!key.matches(KEY) || indexCount <= 0 || commandCount <= 0 || indexCount % 3 != 0)
                throw new IllegalArgumentException("Invalid terrain submission " + key);
        }
    }

    private ShadowRasterSectionRoster() {}

    public static String key(String layer, int x, int y, int z) {
        return layer + ":" + x + ":" + y + ":" + z;
    }

    public static Set<String> readFilter(Path ownedRun) throws IOException {
        return read(ownedRun, FILTER_FILE);
    }

    public static Set<String> readTrace(Path ownedRun) throws IOException {
        return read(ownedRun, TRACE_FILE);
    }

    private static Set<String> read(Path ownedRun, String file) throws IOException {
        var path = ownedRun.resolve(file);
        if (!Files.exists(path)) return Set.of();
        if (!Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS) || Files.size(path) > 1_000_000)
            throw new IOException("Invalid shadow comparison roster file");
        var keys = new HashSet<String>();
        for (String line : Files.readAllLines(path)) {
            if (!line.matches(KEY) || !keys.add(line)) throw new IOException("Invalid or repeated shadow comparison section " + line);
        }
        if (keys.isEmpty()) throw new IOException("Empty shadow comparison roster");
        return Set.copyOf(keys);
    }
}
