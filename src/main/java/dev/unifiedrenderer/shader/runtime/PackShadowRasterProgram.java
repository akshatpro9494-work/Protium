package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.ShaderPreprocessor;
import dev.unifiedrenderer.compiler.ShaderResourceUsage;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import dev.unifiedrenderer.shader.ShaderDirectives;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.ShaderPackPreflight;
import dev.unifiedrenderer.shader.ShaderProgramPlan;
import dev.unifiedrenderer.shader.ShaderPrograms;
import dev.unifiedrenderer.shader.config.ConditionalProperties;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog;

import java.io.IOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Compiles the actual selected shadow raster of a dimension with its original attachments and storage declarations. */
public final class PackShadowRasterProgram {
    private static final String NAME = "shadow";
    /** The second color is for light shafts; the lowest shadow quality writes only the first. */
    private static final java.util.Set<List<Integer>> TARGETS = java.util.Set.of(List.of(0), List.of(0, 1));

    /** @param player without {@code entities}: the player and what they ride still cast */
    public record ModelRoutes(boolean entities, boolean player, boolean blockEntities, String entityProgram, String blockProgram) {
        public boolean none() { return !entities && !player && !blockEntities; }
    }

    /**
     * @param contract null, as all stages, when the pack turns its shadow pass off
     * @param modelVertex the vertex stage for models: the same shader for vertices that are not packed
     * @param storage the images and buffers the pack declares for all its programs
     * @param textures the pack's own images, see {@link PackFramePlan#textures}
     */
    public record Compiled(String packName, String shaderTreeSha256, String settingsSha256, String macroSha256,
                           LegacyShaderTranslator.Contract contract, PackPrepareProgram.Stage vertex, PackPrepareProgram.Stage modelVertex, PackPrepareProgram.Stage fragment,
                           PackStoragePlan.Plan storage, Map<String, String> textures,
                           Map<String, Map<String, Integer>> conventionUses, ModelRoutes models) {
        public Compiled { textures = Map.copyOf(textures); }
        public boolean draws() { return contract != null; }
    }

    private PackShadowRasterProgram() {}

    public static Compiled compile(PackSource input) throws IOException {
        return compile(input, false);
    }

    /** For terrain that stays in GPU memory: vertices are packed and section-local, and every instance carries its offsets. */
    public static Compiled compileResident(PackSource input) throws IOException {
        return compile(input, false, true);
    }

    public static Compiled compile(PackSource input, boolean precise) throws IOException {
        return compile(input, precise, false);
    }

    private static Compiled compile(PackSource input, boolean precise,
                                    boolean resident) throws IOException {
        String program = input.program(NAME);
        var settingsPath = input.settings();
        var saved = SavedShaderOptions.read(settingsPath);
        var macros = input.macros();
        try (var pack = ShaderPack.open(input.pack()); var preprocessor = new ShaderPreprocessor(); var compiler = new VulkanShaderCompiler()) {
            String tree = pack.contentHash();
            var catalog = ShaderOptionCatalog.read(pack);
            ShaderPackPreflight.validateReferenceEnvironment(macros.values(), catalog);
            var options = catalog.apply(saved.values());
            require(!options.hasErrors(), "Selected shadow options failed: " + options.diagnostics());
            var propertyMacros = new TreeMap<>(macros.values());
            propertyMacros.putAll(ConditionalProperties.optionMacros(catalog, options));
            var properties = ConditionalProperties.read(pack, "shaders.properties", propertyMacros);
            require(!properties.duplicateKeys().contains("program." + program + ".enabled"), "Ambiguous shadow program selection");
            require(properties.values().keySet().stream().noneMatch(key -> key.startsWith("alphaTest.shadow") || key.startsWith("alphaTest." + program)),
                    "Selected shadow alpha override requires explicit handling");
            var plan = ShaderProgramPlan.plan(ShaderPrograms.discover(pack), input.dimension().folder(), Set.of(), properties.values());
            var scene = plan.scenePrograms().get(program);
            var storage = PackStoragePlan.compile(properties.values(), 2048, 2048);
            require(storage.supported(), "Selected shadow storage is unsupported: " + storage.issues());
            var textures = PackFramePlan.textures(properties.values());
            String packName = input.pack().getFileName().toString();
            if (scene == null || scene.graphics().isEmpty())
                return new Compiled(packName, tree, PackPrepareProgram.hash(saved.originalBytes()), PackPrepareProgram.hash(macros.originalBytes()),
                        null, null, null, null, storage, textures, Map.of(), new ModelRoutes(false, false, false, "", ""));
            var pair = scene.graphics().orElseThrow();
            require(pair.status() == ShaderProgramPlan.GraphicsStatus.COMPLETE
                    && pair.stages().equals(Map.of(ShaderPrograms.Stage.VERTEX, program + ".vsh", ShaderPrograms.Stage.FRAGMENT, program + ".fsh")),
                    "The selected shadow program requires an explicit stage adapter");
            var formats = PackTerrainSceneProgram.imageFormats(properties.values());
            String vs = pair.stages().get(ShaderPrograms.Stage.VERTEX), fs = pair.stages().get(ShaderPrograms.Stage.FRAGMENT);
            var vertex = preprocessor.preprocess(pack, vs, macros.values(), options.sources());
            var fragment = preprocessor.preprocess(pack, fs, macros.values(), options.sources());
            var targets = ShaderDirectives.parse(fs, ShaderPrograms.Stage.FRAGMENT, fragment.source());
            requireTargets(targets);
            var translator = new LegacyShaderTranslator().packedTerrain(resident).glRasterOrientation(resident);
            var bounds = new LegacyShaderTranslator.Options(0, 0, 1, 0, 0, targets.renderTargets(), formats);
            var translated = translator.translateShadowRasterPair(program, vertex, fragment, bounds);
            require(translated.contract().outputs().stream().map(LegacyShaderTranslator.FragmentOutput::packAttachment)
                    .toList().equals(targets.renderTargets()), "Shadow raster must write every attachment the pack names");
            String source = precise ? precisePosition(translated.vertexSource()) : translated.vertexSource();
            var v = compileStage(compiler, packName, vs, VulkanShaderCompiler.Stage.VERTEX, vertex, source,
                    PackPrepareProgram.hash(source.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            var routes = modelRoutes(plan, properties.values(), input.dimension());
            var models = v;
            if (resident && !routes.none()) {
                var plain = new LegacyShaderTranslator().sectionOffsets(true).glRasterOrientation(true).translateShadowRasterPair(program, vertex, fragment, bounds);
                require(plain.contract().uniformBlock().equals(translated.contract().uniformBlock()) && plain.fragmentHash().equals(translated.fragmentHash()),
                        "The shadow program differs between terrain and models");
                models = compileStage(compiler, packName, vs, VulkanShaderCompiler.Stage.VERTEX, vertex, plain.vertexSource(), plain.vertexHash());
            }
            var f = compileStage(compiler, packName, fs, VulkanShaderCompiler.Stage.FRAGMENT, fragment, translated.fragmentSource(), translated.fragmentHash());
            require(tree.equals(pack.contentHash()) && Arrays.equals(saved.originalBytes(), Files.readAllBytes(settingsPath)), "Selected shadow inputs changed during compilation");
            return new Compiled(packName, tree, PackPrepareProgram.hash(saved.originalBytes()), PackPrepareProgram.hash(macros.originalBytes()),
                    translated.contract(), v, models, f, storage, textures, Map.of("vertex", translator.conventionUses(vertex.source()),
                            "fragment", translator.conventionUses(fragment.source())), routes);
        }
    }

    static ModelRoutes modelRoutes(ShaderProgramPlan.Plan plan, Map<String, String> properties, PackDimension dimension) {
        return new ModelRoutes(shadowEnabled(properties, "shadowEntities", true), shadowEnabled(properties, "shadowPlayer", false),
                shadowEnabled(properties, "shadowBlockEntities", true),
                modelProgram(plan, dimension.folder() + "/shadow_entities"), modelProgram(plan, dimension.folder() + "/shadow_block"));
    }

    private static boolean shadowEnabled(Map<String, String> properties, String name, boolean unless) {
        return switch (properties.getOrDefault(name, Boolean.toString(unless))) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Unsupported shadow directive: " + name);
        };
    }

    private static String modelProgram(ShaderProgramPlan.Plan plan, String name) {
        var scene = plan.scenePrograms().get(name);
        return scene == null ? "" : scene.graphics().map(ShaderProgramPlan.Graphics::name).orElse("");
    }

    static String precisePosition(String source) {
        int version = source.indexOf('\n') + 1;
        require(version > 0 && source.startsWith("#version 450"), "Expected translated Vulkan vertex source");
        return source.substring(0, version) + "precise gl_Position;\n" + source.substring(version);
    }

    static void requireTargets(ShaderDirectives.Result directives) {
        require(directives.stage() == ShaderPrograms.Stage.FRAGMENT && directives.explicitRenderTargets()
                && !directives.hasErrors() && TARGETS.contains(directives.renderTargets()),
                "Unsupported shadow attachments " + directives.renderTargets());
    }

    static PackPrepareProgram.Stage compileStage(VulkanShaderCompiler compiler, String pack, String resource,
            VulkanShaderCompiler.Stage stage, ShaderPreprocessor.Result source, String translated, String translatedHash) {
        var module = compiler.compile(pack, resource, stage, translated, VulkanShaderCompiler.Optimization.SIZE);
        return new PackPrepareProgram.Stage(resource, source.outputHash(), translatedHash, module, ShaderResourceUsage.inspect(module.spirv()));
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
