package dev.unifiedrenderer.shader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** Stage inventory only; does not select fallback programs or schedule rendering passes. */
public final class ShaderPrograms {
    public enum Stage {
        VERTEX("vsh"), FRAGMENT("fsh"), GEOMETRY("gsh"), COMPUTE("csh"),
        TESS_CONTROL("tcs"), TESS_EVALUATION("tes");
        private final String extension;
        Stage(String extension) { this.extension = extension; }
        public String extension() { return extension; }
        static Stage forExtension(String extension) {
            for (Stage stage : values()) if (stage.extension.equals(extension)) return stage;
            return null;
        }
    }
    public record Program(String dimensionDirectory, String name, Map<Stage, String> stages) {
        public Program { stages = Collections.unmodifiableMap(new EnumMap<>(stages)); }
    }
    public record Inventory(List<Program> programs, Map<String, String> textualDimensionMappings,
                            List<String> warnings) {
        public Inventory {
            programs = List.copyOf(programs);
            textualDimensionMappings = Collections.unmodifiableMap(new TreeMap<>(textualDimensionMappings));
            warnings = List.copyOf(warnings);
        }
    }

    private ShaderPrograms() {}

    public static Inventory discover(ShaderPack pack) throws IOException { return pack.once("programs", () -> discoverAll(pack)); }

    private static Inventory discoverAll(ShaderPack pack) throws IOException {
        ShaderMetadata dimensions = ShaderMetadata.read(pack, "dimension.properties");
        Set<String> directories = new TreeSet<>();
        directories.add("");
        Map<String, String> mappings = new TreeMap<>();
        for (var entry : dimensions.textualProperties().entrySet()) {
            if (!entry.getKey().startsWith("dimension.")) continue;
            String folder = entry.getKey().substring("dimension.".length());
            ShaderPack.validateResourcePath(folder);
            if (folder.contains("/")) throw new ShaderPackException(ShaderPackException.Code.INVALID_PROPERTIES,
                    "Dimension shader folder must be a direct child: " + folder);
            directories.add(folder);
            mappings.put(folder, entry.getValue());
        }
        Map<String, EnumMap<Stage, String>> stages = new TreeMap<>();
        for (String resource : pack.resourceNames()) {
            int slash = resource.lastIndexOf('/');
            String folder = slash < 0 ? "" : resource.substring(0, slash);
            if (folder.matches("world-?\\d+")) directories.add(folder);
            if (!directories.contains(folder)) continue;
            String filename = resource.substring(slash + 1);
            int dot = filename.lastIndexOf('.');
            if (dot <= 0) continue;
            Stage stage = Stage.forExtension(filename.substring(dot + 1));
            if (stage == null) continue;
            String name = filename.substring(0, dot);
            if (!name.matches("[A-Za-z0-9_]+")) continue;
            String key = folder + "/" + name;
            stages.computeIfAbsent(key, ignored -> new EnumMap<>(Stage.class)).put(stage, resource);
        }
        List<Program> programs = new ArrayList<>();
        stages.forEach((key, value) -> {
            int slash = key.lastIndexOf('/');
            programs.add(new Program(key.substring(0, slash), key.substring(slash + 1), value));
        });
        List<String> warnings = new ArrayList<>(dimensions.warnings());
        warnings.add("Inventory includes base and dimension stages; runtime dimension precedence, program fallback and pass ordering are not implemented");
        return new Inventory(programs, mappings, warnings);
    }
}
