package dev.unifiedrenderer.shader.runtime;

import com.mojang.renderpearl.api.GpuFormat;
import dev.unifiedrenderer.compiler.ShaderPreprocessor;
import dev.unifiedrenderer.shader.ShaderDirectives;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.ShaderPackPreflight;
import dev.unifiedrenderer.shader.ShaderPrograms;
import dev.unifiedrenderer.shader.ShaderProgramPlan;
import dev.unifiedrenderer.shader.config.ConditionalProperties;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * One dimension's targets and fullscreen schedule, read from the pack's own directives and properties.
 *
 * @param targets colour targets, mip chains, flips and fullscreen passes
 * @param shadow shadow map targets
 * @param textures the images a pack binds itself, by their property: {@code texture.noise}, {@code texture.<stage>.<sampler>}
 *                 and {@code customTexture.<sampler>}
 */
public record PackFramePlan(String shaderTreeSha256, String settingsSha256, PackRuntimePlan.Plan targets, PackShadowTargetPlan shadow,
                            Sizing sizing, Map<String, String> textures) {
    public PackFramePlan { textures = Map.copyOf(textures); }

    /** The same targets for another window; nothing is read or preprocessed again. */
    public interface Sizing { PackRuntimePlan.Plan at(int width, int height); }

    /** The pack's own images among its properties. */
    static Map<String, String> textures(Map<String, String> properties) {
        var result = new TreeMap<String, String>();
        properties.forEach((key, value) -> {
            if (key.startsWith("texture.") || key.startsWith("customTexture.")) result.put(key, value.strip());
        });
        return result;
    }

    /** Iris visits programs in this order, so a later directive for the same buffer wins. */
    private static final List<String> SCENE_ORDER = List.of("shadow", "shadow_solid", "shadow_cutout", "shadow_water",
            "shadow_entities", "shadow_lightning", "shadow_block", "gbuffers_basic", "gbuffers_line", "gbuffers_textured",
            "gbuffers_textured_lit", "gbuffers_skybasic", "gbuffers_skytextured", "gbuffers_clouds", "gbuffers_terrain",
            "gbuffers_terrain_solid", "gbuffers_terrain_cutout", "gbuffers_damagedblock", "gbuffers_block",
            "gbuffers_block_translucent", "gbuffers_beaconbeam", "gbuffers_item", "gbuffers_entities",
            "gbuffers_entities_translucent", "gbuffers_lightning", "gbuffers_particles", "gbuffers_particles_translucent",
            "gbuffers_entities_glowing", "gbuffers_armor_glint", "gbuffers_spidereyes", "gbuffers_hand", "gbuffers_weather",
            "gbuffers_water", "gbuffers_hand_water", "dh_terrain", "dh_water", "dh_generic", "dh_shadow", "final");
    private static final Set<ShaderProgramPlan.Family> SCHEDULED = Set.of(ShaderProgramPlan.Family.DEFERRED,
            ShaderProgramPlan.Family.COMPOSITE, ShaderProgramPlan.Family.FINAL);
    private static final Pattern SAMPLER = Pattern.compile("\\buniform\\s+(?:(?:lowp|mediump|highp)\\s+)?[iu]?sampler[A-Za-z0-9_]*"
            + "\\s+([A-Za-z_][A-Za-z_0-9]*)\\s*(?:\\[[^\\]]*\\])?\\s*;");
    private static final Pattern FULLSCREEN = Pattern.compile("(?:.*/)?(?:(?:deferred|composite)[0-9]*|final)\\.fsh");

    /** All that the plan is made from: plain data, unlike the plan with its {@link Sizing}. */
    public record Parts(String packName, String tree, String settings, int shadowResolution, List<ShaderDirectives.Result> visited, List<PackRuntimePlan.Fullscreen> schedule,
                        Set<Integer> sceneTargets, Map<String, String> properties, Map<String, String> optionMacros) {
        public PackFramePlan plan(int width, int height) {
            Sizing sizing = (w, h) -> PackRuntimePlan.compile(visited, schedule, sceneTargets, properties, optionMacros, w, h, GpuFormat.RGBA8_UNORM);
            return new PackFramePlan(tree, settings, sizing.at(width, height), PackShadowTargetPlan.fromDirectives(packName, settings, shadowResolution, visited),
                    sizing, textures(properties));
        }
    }

    /** @param shadowResolution resolved {@code shadowMapResolution}; the caller owns the dimension's shadow policy */
    public static PackFramePlan compile(PackSource input, int shadowResolution, int width, int height) throws IOException {
        return parts(input, shadowResolution).plan(width, height);
    }

    public static Parts parts(PackSource input, int shadowResolution) throws IOException {
        var environment = input.macros();
        String dimension = input.dimension().folder();
        var saved = SavedShaderOptions.read(input.settings());
        try (var pack = ShaderPack.open(input.pack())) {
            String tree = pack.contentHash();
            var catalog = ShaderOptionCatalog.read(pack);
            ShaderPackPreflight.validateReferenceEnvironment(environment.values(), catalog);
            var options = catalog.apply(saved.values());
            if (options.hasErrors()) throw new IllegalArgumentException("Invalid pack options: " + options.diagnostics());
            var optionMacros = ConditionalProperties.optionMacros(catalog, options);
            var macros = new TreeMap<>(environment.values());
            macros.putAll(optionMacros);
            var properties = ConditionalProperties.read(pack, "shaders.properties", macros).values();
            var inventory = ShaderPrograms.discover(pack);

            var fragments = new TreeMap<String, ShaderDirectives.Result>();
            var sampled = new TreeMap<String, List<String>>();
            record Read(String name, ShaderDirectives.Result directives, List<String> sampled) {}
            // Each on its own, side by side: this is most of the work.
            var read = inventory.programs().parallelStream()
                    .filter(program -> program.stages().containsKey(ShaderPrograms.Stage.FRAGMENT) && program.dimensionDirectory().equals(dimension))
                    .map(program -> {
                        String resource = program.stages().get(ShaderPrograms.Stage.FRAGMENT);
                        try (var preprocessor = new ShaderPreprocessor()) {
                            String source = preprocessor.preprocess(pack, resource, environment.values(), options.sources()).source();
                            return new Read(program.name(), ShaderDirectives.parse(resource, ShaderPrograms.Stage.FRAGMENT, source), samplers(source));
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    }).toList();
            for (var one : read) {
                fragments.put(one.name(), one.directives());
                sampled.put(one.name(), one.sampled());
            }
            var visited = new ArrayList<ShaderDirectives.Result>();
            for (String family : List.of("shadowcomp", "begin", "prepare")) family(fragments, family, visited);
            for (String name : SCENE_ORDER) if (fragments.containsKey(name)) visited.add(fragments.get(name));
            for (String family : List.of("deferred", "composite")) family(fragments, family, visited);

            var schedule = new ArrayList<PackRuntimePlan.Fullscreen>();
            for (var pass : ShaderProgramPlan.plan(inventory, dimension, Set.of(), properties).passes()) {
                if (!SCHEDULED.contains(pass.family()) || pass.graphics().isEmpty()) continue;
                String name = pass.name().substring(pass.name().lastIndexOf('/') + 1);
                var fragment = fragments.get(name);
                if (fragment != null) schedule.add(new PackRuntimePlan.Fullscreen(name, pass.family(), fragment,
                        sampled.get(name), !pass.computes().isEmpty()));
            }
            var sceneTargets = new TreeSet<Integer>();
            for (var source : visited) {
                for (String buffer : source.buffers().keySet()) PackRuntimePlan.colorIndex(buffer).ifPresent(sceneTargets::add);
                if (!FULLSCREEN.matcher(source.resource()).matches()) sceneTargets.addAll(source.renderTargets());
            }
            String settings = PackPrepareProgram.hash(saved.originalBytes());
            return new Parts(input.pack().getFileName().toString(), tree, settings, shadowResolution, visited, schedule, sceneTargets, properties, optionMacros);
        } catch (UncheckedIOException failure) {
            throw failure.getCause();
        }
    }

    private static void family(Map<String, ShaderDirectives.Result> fragments, String family, List<ShaderDirectives.Result> output) {
        fragments.keySet().stream().filter(name -> name.matches(family + "(?:[1-9][0-9]?)?"))
                .sorted(Comparator.comparingInt(name -> name.equals(family) ? 0 : Integer.parseInt(name.substring(family.length()))))
                .forEach(name -> output.add(fragments.get(name)));
    }

    private static List<String> samplers(String source) {
        var names = new TreeSet<String>();
        var declarations = SAMPLER.matcher(code(source));
        while (declarations.find()) names.add(declarations.group(1));
        return List.copyOf(names);
    }

    /** The source with comments and literals blanked, so only live declarations match. */
    private static String code(String source) {
        char[] result = source.toCharArray();
        boolean line = false, block = false;
        for (int i = 0; i < result.length; i++) {
            char c = result[i], next = i + 1 < result.length ? result[i + 1] : 0;
            boolean newline = c == '\n' || c == '\r';
            if (line) {
                if (newline) line = false;
                else result[i] = ' ';
            } else if (block) {
                if (!newline) result[i] = ' ';
                if (c == '*' && next == '/') {
                    result[++i] = ' ';
                    block = false;
                }
            } else if (c == '/' && (next == '/' || next == '*')) {
                line = next == '/';
                block = !line;
                result[i] = result[++i] = ' ';
            }
        }
        return new String(result);
    }
}
