package dev.unifiedrenderer.shader.runtime;

import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** The three program folders of a pack. The constant names are the ones the Euphoria companion mod puts into its macro. */
public enum PackDimension {
    OVERWORLD("world0", "minecraft:overworld"),
    NETHER("world-1", "minecraft:the_nether"),
    END("world1", "minecraft:the_end");

    private static final String PREFIX = "dimension.";
    private final String folder, id;

    PackDimension(String folder, String id) {
        this.folder = folder;
        this.id = id;
    }

    /** Folder of the dimension's programs. */
    public String folder() { return folder; }
    /** The game's own name of the dimension. */
    public String id() { return id; }

    /**
     * The programs that the pack's {@code dimension.properties} names for a dimension, or empty when it does not name it. A further
     * folder, for example for dimensions in space, counts as the overworld: such folders hold its programs with small changes.
     *
     * @param patterns whether a star stands for any text, as with the companion mod of Euphoria Patches. A star alone comes last.
     */
    public static Optional<PackDimension> named(String id, Map<String, String> properties, boolean patterns) {
        PackDimension other = null;
        for (var line : properties.entrySet()) {
            if (!line.getKey().startsWith(PREFIX)) continue;
            String folder = line.getKey().substring(PREFIX.length());
            var programs = Arrays.stream(values()).filter(value -> value.folder.equals(folder)).findFirst().orElse(OVERWORLD);
            for (String name : line.getValue().strip().split("\\s+")) {
                if (patterns && name.equals("*")) other = programs;
                else if (means(name.indexOf(':') < 0 ? "minecraft:" + name : name, id, patterns)) return Optional.of(programs);
            }
        }
        return Optional.ofNullable(other);
    }

    private static boolean means(String name, String id, boolean patterns) {
        if (!patterns || name.indexOf('*') < 0) return name.equals(id);
        return id.matches(Arrays.stream(name.split("\\*", -1)).map(Pattern::quote).collect(Collectors.joining(".*")));
    }

    /** Empty for a dimension of a mod. */
    public static Optional<PackDimension> of(String id) {
        return Arrays.stream(values()).filter(value -> value.id.equals(id)).findFirst();
    }
}
