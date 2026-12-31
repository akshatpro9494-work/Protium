package dev.unifiedrenderer.shader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static dev.unifiedrenderer.shader.ShaderPrograms.Stage;

/**
 * Bounded, deterministic source selection. This is not a frame graph or a GPU executor.
 * The caller selects one shader directory; dimension IDs and wildcards are not resolved here.
 */
public final class ShaderProgramPlan {
    public static final int MAX_PROGRAMS = 16_384;
    public static final int MAX_PROPERTIES = 32_768;
    private static final int MAX_TEXT = 4_096;

    /** This ordering groups source families, not individual Minecraft scene draw calls. */
    public enum Family {
        SETUP("setup", false, true), BEGIN("begin", true, true),
        SHADOW("shadow", false, false), SHADOWCOMP("shadowcomp", true, true),
        PREPARE("prepare", true, true), DEFERRED("deferred", true, true),
        COMPOSITE("composite", true, true), FINAL("final", true, false);
        private final String prefix;
        private final boolean fullscreen;
        private final boolean numbered;
        Family(String prefix, boolean fullscreen, boolean numbered) {
            this.prefix = prefix;
            this.fullscreen = fullscreen;
            this.numbered = numbered;
        }
        public String prefix() { return prefix; }
        public boolean fullscreen() { return fullscreen; }
        public boolean initializationOnly() { return this == SETUP; }
    }

    public enum GraphicsStatus { COMPLETE, GENERATED_VERTEX_REQUIRED }
    public enum Severity { WARNING, UNSUPPORTED }
    public enum SceneStatus { SOURCE, GENERATED_VERTEX_REQUIRED, NO_PACK_SOURCE }
    public record Diagnostic(Severity severity, String program, String message) {}

    public record Graphics(String name, Map<Stage, String> stages, GraphicsStatus status) {
        public Graphics {
            EnumMap<Stage, String> copy = new EnumMap<>(Stage.class);
            copy.putAll(stages);
            stages = Collections.unmodifiableMap(copy);
        }
    }
    public record Compute(String name, String resource) {}
    /** Computes precede the optional graphics stage. SETUP is load/resize work, not per-frame work. */
    public record Pass(Family family, int index, String name, Optional<Graphics> graphics,
                       List<Compute> computes) {
        public Pass { computes = List.copyOf(computes); }
    }
    /** attemptedNames records whole-program fallback traversal; no stages are combined. */
    public record SceneProgram(String requestedName, List<String> attemptedNames,
                               Optional<Graphics> graphics, SceneStatus status) {
        public SceneProgram { attemptedNames = List.copyOf(attemptedNames); }
    }
    public record Plan(String dimensionDirectory, List<Pass> passes,
                       Map<String, SceneProgram> scenePrograms, Set<String> disabledPrograms,
                       List<Diagnostic> diagnostics) {
        public Plan {
            passes = List.copyOf(passes);
            scenePrograms = Collections.unmodifiableMap(new LinkedHashMap<>(scenePrograms));
            disabledPrograms = Collections.unmodifiableSet(new TreeSet<>(disabledPrograms));
            diagnostics = List.copyOf(diagnostics);
        }
        /** Only the source-selection subset is supported; this does not imply pack compatibility. */
        public boolean supported() {
            return diagnostics.stream().noneMatch(d -> d.severity() == Severity.UNSUPPORTED);
        }
        public boolean executable() { return false; }
    }

    // Fallback relationships verified against installed Iris 1.11.7 ProgramId metadata.
    // An empty parent marks the end of the pack-source chain, not a generated shader.
    private static final Map<String, String> SCENE_FALLBACKS = sceneFallbacks();

    private ShaderProgramPlan() {}

    /**
     * Selects the explicitly named directory wholesale ("" means the base shader directory).
     * Disabled identities are exact paths without extensions, e.g. "world0/composite".
     * Only literal true/false program-enabled values are accepted. Other expressions produce
     * UNSUPPORTED diagnostics and conservatively exclude the affected source identity.
     * Malformed/beyond-budget inventories throw IllegalArgumentException before planning.
     */
    public static Plan plan(ShaderPrograms.Inventory inventory, String dimensionDirectory,
                            Set<String> disabledPrograms, Map<String, String> effectiveProperties) {
        Objects.requireNonNull(inventory, "inventory");
        Objects.requireNonNull(disabledPrograms, "disabledPrograms");
        Objects.requireNonNull(effectiveProperties, "effectiveProperties");
        directory(dimensionDirectory);
        limit(inventory.programs().size(), MAX_PROGRAMS, "programs");
        limit(disabledPrograms.size(), MAX_PROGRAMS, "disabled programs");
        limit(effectiveProperties.size(), MAX_PROPERTIES, "properties");
        TreeMap<String, ShaderPrograms.Program> selected = new TreeMap<>();
        Set<String> allIdentities = new TreeSet<>();
        for (ShaderPrograms.Program program : inventory.programs()) {
            Objects.requireNonNull(program, "program");
            directory(program.dimensionDirectory());
            basename(program.name());
            String identity = qualify(program.dimensionDirectory(), program.name());
            if (!allIdentities.add(identity)) throw invalid("Duplicate program: " + identity);
            for (var stage : program.stages().entrySet()) {
                Objects.requireNonNull(stage.getKey(), "stage");
                if (!Objects.equals(stage.getValue(), identity + "." + stage.getKey().extension())) {
                    throw invalid("Stage resource does not match program identity: " + identity);
                }
            }
            if (program.dimensionDirectory().equals(dimensionDirectory)) selected.put(program.name(), program);
        }
        List<Diagnostic> diagnostics = new ArrayList<>();
        Set<String> disabled = new TreeSet<>();
        for (String identity : disabledPrograms) {
            identity(identity);
            disabled.add(identity);
        }
        // Sorting makes diagnostic order independent of caller Map implementation.
        TreeMap<String, String> properties = new TreeMap<>();
        for (var property : effectiveProperties.entrySet()) {
            bounded(property.getKey(), "property key");
            String key = property.getKey();
            if (!(key.startsWith("program.") && key.endsWith(".enabled"))
                    && !key.equals("allowConcurrentCompute") && !key.equals("skipAllRendering")) continue;
            bounded(property.getValue(), "property value");
            properties.put(key, property.getValue());
        }
        for (var property : properties.entrySet()) {
            String key = property.getKey();
            if (!key.startsWith("program.") || !key.endsWith(".enabled")) continue;
            if (key.length() <= 16) throw invalid("Missing program identity in enable property");
            String identity = key.substring(8, key.length() - 8);
            identity(identity);
            String value = property.getValue().trim();
            if (value.equals("false")) disabled.add(identity);
            else if (!value.equals("true")) {
                disabled.add(identity);
                issue(diagnostics, Severity.UNSUPPORTED, identity,
                        "Program enable expressions require an evaluator; source excluded");
            }
        }
        for (String key : List.of("allowConcurrentCompute", "skipAllRendering")) {
            String value = properties.get(key);
            if (value != null && !value.trim().equals("false")) {
                issue(diagnostics, Severity.UNSUPPORTED, "", key + " is outside this source-selection contract");
            }
        }
        if (selected.isEmpty()) {
            issue(diagnostics, Severity.UNSUPPORTED, dimensionDirectory,
                    "Selected directory has no inventoried stages; folder existence and dimension mapping are not inferred");
        }
        Set<String> consumed = new TreeSet<>();
        List<Pass> passes = new ArrayList<>();
        for (Family family : Family.values()) {
            for (int index = 0; index < (family.numbered ? 100 : 1); index++) {
                String name = family.prefix + (index == 0 ? "" : index);
                String qualified = qualify(dimensionDirectory, name);
                List<Compute> computes = computes(selected, name, dimensionDirectory, disabled,
                        family != Family.SETUP, consumed, diagnostics);
                Optional<Graphics> graphics = family.fullscreen
                        ? graphics(selected.get(name), disabled, consumed, diagnostics) : Optional.empty();
                if (graphics.isPresent() || !computes.isEmpty()) {
                    passes.add(new Pass(family, index, qualified, graphics, computes));
                }
            }
        }
        Map<String, Optional<Graphics>> availableScene = new LinkedHashMap<>();
        for (String name : SCENE_FALLBACKS.keySet()) {
            availableScene.put(name, graphics(selected.get(name), disabled, consumed, diagnostics));
        }
        Map<String, SceneProgram> scenes = new LinkedHashMap<>();
        for (String requested : SCENE_FALLBACKS.keySet()) {
            List<String> attempted = new ArrayList<>();
            Optional<Graphics> found = Optional.empty();
            String current = requested;
            while (!current.isEmpty()) {
                attempted.add(qualify(dimensionDirectory, current));
                found = availableScene.get(current);
                if (found.isPresent()) break;
                current = SCENE_FALLBACKS.get(current);
            }
            SceneStatus status = found.map(g -> g.status() == GraphicsStatus.COMPLETE
                    ? SceneStatus.SOURCE : SceneStatus.GENERATED_VERTEX_REQUIRED).orElse(SceneStatus.NO_PACK_SOURCE);
            String requestedName = qualify(dimensionDirectory, requested);
            scenes.put(requestedName, new SceneProgram(requestedName, attempted, found, status));
        }
        for (var program : selected.values()) {
            String qualified = qualify(dimensionDirectory, program.name());
            if (disabled.contains(qualified)) continue;
            for (var stage : program.stages().entrySet()) {
                if (!consumed.contains(stage.getValue())) {
                    issue(diagnostics, Severity.WARNING, qualified,
                            "Stage not selected by known pass rules: " + stage.getValue());
                }
            }
        }
        return new Plan(dimensionDirectory, passes, scenes, disabled, diagnostics);
    }

    private static List<Compute> computes(Map<String, ShaderPrograms.Program> selected, String name,
                                           String directory, Set<String> disabled, boolean companions,
                                           Set<String> consumed, List<Diagnostic> diagnostics) {
        List<Compute> result = new ArrayList<>();
        addCompute(selected.get(name), directory, disabled, consumed).ifPresent(result::add);
        if (!companions) return result;
        boolean gap = false;
        for (char suffix = 'a'; suffix <= 'z'; suffix++) {
            String child = name + "_" + suffix;
            ShaderPrograms.Program program = selected.get(child);
            String qualified = qualify(directory, child);
            if (!gap) {
                Optional<Compute> compute = addCompute(program, directory, disabled, consumed);
                if (compute.isPresent()) result.add(compute.get());
                else gap = true;
            } else if (program != null && program.stages().containsKey(Stage.COMPUTE)
                    && !disabled.contains(qualified)) {
                // Track the ignored resource so it receives one precise diagnostic.
                consumed.add(program.stages().get(Stage.COMPUTE));
                issue(diagnostics, Severity.WARNING, qualified,
                        "Compute companion ignored after first missing or disabled lettered companion");
            }
        }
        return result;
    }

    private static Optional<Compute> addCompute(ShaderPrograms.Program program, String directory,
                                                Set<String> disabled, Set<String> consumed) {
        if (program == null) return Optional.empty();
        String qualified = qualify(directory, program.name());
        String resource = program.stages().get(Stage.COMPUTE);
        if (resource == null || disabled.contains(qualified)) return Optional.empty();
        consumed.add(resource);
        return Optional.of(new Compute(qualified, resource));
    }

    private static Optional<Graphics> graphics(ShaderPrograms.Program program, Set<String> disabled,
                                               Set<String> consumed, List<Diagnostic> diagnostics) {
        if (program == null) return Optional.empty();
        String qualified = qualify(program.dimensionDirectory(), program.name());
        if (disabled.contains(qualified)) return Optional.empty();
        EnumMap<Stage, String> stages = new EnumMap<>(Stage.class);
        program.stages().forEach((stage, resource) -> {
            if (stage != Stage.COMPUTE) {
                stages.put(stage, resource);
                consumed.add(resource);
            }
        });
        if (!stages.containsKey(Stage.FRAGMENT)) {
            if (!stages.isEmpty()) issue(diagnostics, Severity.WARNING, qualified,
                    "Missing fragment stage; graphics source is unavailable and whole-program fallback may apply");
            return Optional.empty();
        }
        GraphicsStatus status = stages.containsKey(Stage.VERTEX)
                ? GraphicsStatus.COMPLETE : GraphicsStatus.GENERATED_VERTEX_REQUIRED;
        if (status == GraphicsStatus.GENERATED_VERTEX_REQUIRED) {
            issue(diagnostics, Severity.UNSUPPORTED, qualified,
                    "Iris supplies a legacy vertex shader for fragment-only programs; generation is not implemented");
        }
        if (stages.containsKey(Stage.TESS_CONTROL) || stages.containsKey(Stage.TESS_EVALUATION)) {
            issue(diagnostics, Severity.UNSUPPORTED, qualified,
                    "Tessellation stages require feature-gated loading and execution not modeled here");
        }
        return Optional.of(new Graphics(qualified, stages, status));
    }

    private static Map<String, String> sceneFallbacks() {
        LinkedHashMap<String, String> result = new LinkedHashMap<>();
        result.put("shadow", "");
        for (String name : List.of("solid", "cutout", "water", "entities", "block")) {
            result.put("shadow_" + name, "shadow");
        }
        result.put("shadow_lightning", "shadow_entities");
        result.put("gbuffers_basic", "");
        fallback(result, "basic", "line", "textured", "skybasic");
        fallback(result, "textured", "textured_lit", "skytextured", "clouds", "beaconbeam", "armor_glint", "spidereyes");
        fallback(result, "textured_lit", "terrain", "item", "entities", "particles", "hand", "weather");
        fallback(result, "terrain", "terrain_solid", "terrain_cutout", "damagedblock", "block", "water");
        fallback(result, "block", "block_translucent");
        fallback(result, "entities", "entities_translucent", "entities_glowing", "lightning");
        fallback(result, "particles", "particles_translucent");
        fallback(result, "hand", "hand_water");
        result.put("dh_terrain", "");
        result.put("dh_water", "dh_terrain");
        result.put("dh_generic", "dh_terrain");
        result.put("dh_shadow", "");
        return Collections.unmodifiableMap(result);
    }
    private static void fallback(Map<String, String> result, String parent, String... children) {
        for (String child : children) result.put("gbuffers_" + child, "gbuffers_" + parent);
    }
    private static void issue(List<Diagnostic> diagnostics, Severity severity, String program, String message) {
        diagnostics.add(new Diagnostic(severity, program, message));
    }
    private static String qualify(String directory, String name) {
        return directory.isEmpty() ? name : directory + "/" + name;
    }
    private static void directory(String directory) {
        bounded(directory, "directory");
        if (directory.isEmpty()) return;
        if (directory.contains("/")) throw invalid("Dimension directory must be a direct child");
        try { ShaderPack.validateResourcePath(directory); }
        catch (ShaderPackException e) { throw invalid("Invalid dimension directory"); }
    }
    private static void basename(String name) {
        bounded(name, "program name");
        if (name.isEmpty() || !name.matches("[A-Za-z0-9_]+")) throw invalid("Invalid program name");
    }
    private static void identity(String identity) {
        bounded(identity, "program identity");
        int slash = identity.lastIndexOf('/');
        directory(slash < 0 ? "" : identity.substring(0, slash));
        basename(identity.substring(slash + 1));
    }
    private static void bounded(String value, String label) {
        if (value == null || value.length() > MAX_TEXT) throw invalid("Invalid or oversized " + label);
    }
    private static void limit(int size, int maximum, String label) {
        if (size > maximum) throw invalid("Too many " + label + "; limit " + maximum);
    }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
