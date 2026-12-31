package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.ShaderPreprocessor;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import dev.unifiedrenderer.game.Pipelines;
import dev.unifiedrenderer.shader.ShaderDirectives;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.ShaderPackPreflight;
import dev.unifiedrenderer.shader.ShaderProgramPlan;
import dev.unifiedrenderer.shader.ShaderPrograms;
import dev.unifiedrenderer.shader.config.ConditionalProperties;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** Selected solid and cutout terrain pair, and the other scene programs, of one dimension. */
public final class PackTerrainSceneProgram {
    private static final String NAME = "gbuffers_terrain", CUTOUT = "gbuffers_terrain_cutout";
    private static final String WATER = "gbuffers_water", WEATHER = "gbuffers_weather", CLOUDS = "gbuffers_clouds";
    /** The sampler that {@link #masked} adds. */
    public static final String WATER_MASK = "urWaterMask";
    /** Attachments of the recorded terrain replays. */
    private static final List<Integer> REPLAY_TARGETS = List.of(0, 6, 4, 9), TRACE_TARGETS = List.of(0, 6, 4, 9, 15, 16);

    /**
     * @param targets color targets in attachment order
     * @param unblended those that shaders.properties takes out of blending ({@code blend.<program>.<target>=off})
     * @param mesh the vertex shader as a mesh shader, for opaque terrain that stays in GPU memory
     */
    public record Compiled(String shaderTree, String settingsHash, LegacyShaderTranslator.Contract contract,
                           PackPrepareProgram.Stage vertex, PackPrepareProgram.Stage fragment,
                           List<Integer> targets, Set<Integer> unblended, boolean trace, TerrainMotion motion,
                           Optional<VulkanShaderCompiler.Module> mesh, Optional<VulkanShaderCompiler.Module> depth) {
        public Compiled {
            targets = List.copyOf(targets);
            unblended = Set.copyOf(unblended);
        }
        /** Which attachments of a blended draw blend. */
        public List<Boolean> blended() { return targets.stream().map(target -> !unblended.contains(target)).toList(); }
    }

    private static final java.util.regex.Pattern OTHER_WRITES = java.util.regex.Pattern.compile("\\b(?:imageStore|imageAtomic\\w+|atomic\\w+)\\b");

    private PackTerrainSceneProgram() {}

    public static Compiled compile(PackSource source) throws IOException {
        return compile(source, false);
    }

    public static Compiled compile(PackSource source, boolean precise) throws IOException {
        return compile(source, precise, true, false);
    }

    public static Compiled compile(PackSource source, boolean precise,
                                   boolean forwardFragmentDepth, boolean trace) throws IOException {
        return compile(source, precise, forwardFragmentDepth, trace, NAME, false);
    }

    /** Opaque and water terrain that stays in GPU memory: see {@link LegacyShaderTranslator#packedTerrain}. */
    public static Compiled compileResident(PackSource source) throws IOException {
        return compile(source, false, true, false, NAME, true);
    }

    /** The program for terrain with holes, like leaves. Empty when the pack draws it with that of the other opaque terrain. */
    public static Optional<Compiled> compileCutout(PackSource source) throws IOException {
        try (var pack = ShaderPack.open(source.pack())) {
            var catalog = ShaderOptionCatalog.read(pack);
            var macros = new TreeMap<>(source.macros().values());
            macros.putAll(ConditionalProperties.optionMacros(catalog, catalog.apply(SavedShaderOptions.read(source.settings()).values())));
            var plan = ShaderProgramPlan.plan(ShaderPrograms.discover(pack), source.dimension().folder(), Set.of(),
                    ConditionalProperties.read(pack, "shaders.properties", macros).values());
            if (stages(plan, source.program(NAME), "_solid").equals(stages(plan, source.program(NAME), "_cutout"))) return Optional.empty();
        }
        return Optional.of(compile(source, false, true, false, CUTOUT, true));
    }

    /** The files that the pack draws a layer of the terrain with. */
    private static Map<ShaderPrograms.Stage, String> stages(ShaderProgramPlan.Plan plan, String program, String layer) {
        for (String name : List.of(program + layer, program)) {
            var found = plan.scenePrograms().get(name);
            if (found == null || found.graphics().isEmpty()) continue;
            var stages = found.graphics().orElseThrow().stages();
            if (stages.keySet().equals(Set.of(ShaderPrograms.Stage.VERTEX, ShaderPrograms.Stage.FRAGMENT))) return stages;
        }
        throw new IllegalArgumentException("Could not resolve the selected terrain pair " + program + layer);
    }

    public static Compiled compileWater(PackSource source) throws IOException {
        return compile(source, false, true, false, WATER, true);
    }

    public static Compiled compileFeature(PackSource source, FeatureProgram program) throws IOException {
        return compileFeature(source, program, program.source());
    }

    public static Compiled compileWeather(PackSource source) throws IOException {
        return compile(source, false, true, false, WEATHER, false);
    }

    /** Empty when the pack replaces the game's clouds. */
    public static Optional<PackCloudProgram.Compiled> compileClouds(PackSource source) throws IOException {
        Map<String, String> properties;
        try (var pack = ShaderPack.open(source.pack())) {
            var catalog = ShaderOptionCatalog.read(pack);
            var macros = new TreeMap<>(source.macros().values());
            macros.putAll(ConditionalProperties.optionMacros(catalog, catalog.apply(SavedShaderOptions.read(source.settings()).values())));
            properties = ConditionalProperties.read(pack, "shaders.properties", macros).values();
        }
        var style = PackCloudProgram.style(properties);
        if (style.isEmpty()) return Optional.empty();
        return Optional.of(new PackCloudProgram.Compiled(compile(source, false, true, false, CLOUDS, false), style.get(),
                PackCloudProgram.alphaReference(properties)));
    }

    /** The program of both particle passes and of the world border. */
    public static Compiled compileParticles(PackSource source) throws IOException {
        return compileFeature(source, null, "gbuffers_textured");
    }

    /** @param feature null for particles */
    private static Compiled compileFeature(PackSource source, FeatureProgram feature, String name) throws IOException {
        boolean particle = feature == null, glint = !particle && feature.glint();
        var saved = SavedShaderOptions.read(source.settings());
        var macros = new TreeMap<>(source.macros().values());
        try (var pack = ShaderPack.open(source.pack()); var preprocessor = new ShaderPreprocessor();
             var compiler = new VulkanShaderCompiler()) {
            var catalog = ShaderOptionCatalog.read(pack);
            ShaderPackPreflight.validateReferenceEnvironment(macros, catalog);
            if (glint) macros.put("IRIS_INLINE_GLINT", "1");
            var options = catalog.apply(saved.values());
            if (options.hasErrors()) throw new IllegalArgumentException("Invalid feature options: " + options.diagnostics());
            var propertyMacros = new TreeMap<>(macros);
            propertyMacros.putAll(ConditionalProperties.optionMacros(catalog, options));
            var properties = ConditionalProperties.read(pack, "shaders.properties", propertyMacros);
            var plan = ShaderProgramPlan.plan(ShaderPrograms.discover(pack), source.dimension().folder(), Set.of(), properties.values());
            String resource = selected(plan, source.program(name));
            if (particle && (!selected(plan, source.program("gbuffers_particles")).equals(resource)
                    || !selected(plan, source.program("gbuffers_particles_translucent")).equals(resource)
                    || !"mixed".equals(properties.values().get("particles.ordering"))))
                throw new IllegalArgumentException("Particles with programs or an ordering of their own are not supported");
            String vertexName = resource + ".vsh", fragmentName = resource + ".fsh";
            var vertex = preprocessor.preprocess(pack, vertexName, macros, options.sources());
            var fragment = preprocessor.preprocess(pack, fragmentName, macros, options.sources());
            var directives = ShaderDirectives.parse(fragmentName, ShaderPrograms.Stage.FRAGMENT, fragment.source());
            var targets = targets(directives);
            var translated = new LegacyShaderTranslator().glRasterOrientation(true).translateTerrainRasterPair(resource,
                    particle ? particleNormal(vertex) : adapted(vertex, true, feature),
                    particle ? fragment : adapted(fragment, false, feature),
                    new LegacyShaderTranslator.Options(0, 0, 1, 0, 0, targets, imageFormats(properties.values()), true, true),
                    LegacyShaderTranslator.SceneInterface.empty(), true);
            var packName = source.pack().getFileName().toString();
            return new Compiled(pack.contentHash(), PackPrepareProgram.hash(saved.originalBytes()), translated.contract(),
                    PackShadowRasterProgram.compileStage(compiler, packName, vertexName, VulkanShaderCompiler.Stage.VERTEX,
                            vertex, translated.vertexSource(), translated.vertexHash()),
                    PackShadowRasterProgram.compileStage(compiler, packName, fragmentName, VulkanShaderCompiler.Stage.FRAGMENT,
                            fragment, translated.fragmentSource(), translated.fragmentHash()),
                    targets, unblended(properties.values(), resource, targets), false, TerrainMotion.UNKNOWN, Optional.empty(), Optional.empty());
        }
    }

    /**
     * The fragment shader with its colors as plain variables. The compiler drops everything that only served them, and what is
     * left discards the same pixels. Empty for a shader that also writes elsewhere.
     */
    static Optional<String> withoutColors(String source, List<LegacyShaderTranslator.FragmentOutput> outputs) {
        if (OTHER_WRITES.matcher(source).find()) return Optional.empty();
        for (var output : outputs) {
            String declaration = "layout(location=" + output.location() + ") out vec4 " + output.name() + ";";
            if (!source.contains(declaration)) throw new IllegalStateException("Missing color output " + output.name());
            source = source.replace(declaration, "vec4 " + output.name() + ";");
        }
        return Optional.of(source);
    }

    /** The program Iris uses for {@code program}: itself or its nearest fallback in the pack. */
    private static String selected(ShaderProgramPlan.Plan plan, String program) {
        var scene = plan.scenePrograms().get(program);
        var graphics = scene == null ? null : scene.graphics().orElse(null);
        if (graphics == null || graphics.status() != ShaderProgramPlan.GraphicsStatus.COMPLETE)
            throw new IllegalArgumentException("The pack has no complete program for " + program);
        return graphics.name();
    }

    /** Iris draws a program without a target comment into the first target. */
    static List<Integer> targets(ShaderDirectives.Result directives) {
        if (directives.hasErrors()) throw new IllegalArgumentException("Invalid draw targets: " + directives.diagnostics());
        return directives.explicitRenderTargets() ? directives.renderTargets() : List.of(0);
    }

    /** The formats of the images a pack declares, by the names its programs give them. */
    static Map<String, String> imageFormats(Map<String, String> properties) {
        var formats = new TreeMap<String, String>();
        PackStoragePlan.compile(properties, 1, 1).images().forEach((name, image) ->
                formats.put(name, image.internalFormat().toLowerCase(java.util.Locale.ROOT)));
        return formats;
    }

    /** The one blend function the packs set for a whole program, which is also what the game uses there. */
    private static final String TRANSLUCENT_BLEND = "SRC_ALPHA ONE_MINUS_SRC_ALPHA ONE ONE_MINUS_SRC_ALPHA";

    static Set<Integer> unblended(Map<String, String> properties, String resource, List<Integer> targets) {
        String program = resource.substring(resource.lastIndexOf('/') + 1);
        String whole = properties.getOrDefault("blend." + program, TRANSLUCENT_BLEND).strip();
        if (whole.equalsIgnoreCase("off")) return Set.copyOf(targets);
        if (!whole.equals(TRANSLUCENT_BLEND)) throw new IllegalArgumentException("Unsupported blending of " + program + ": " + whole);
        return targets.stream().filter(target -> "off".equalsIgnoreCase(
                properties.getOrDefault("blend." + program + ".colortex" + target, "").strip())).collect(java.util.stream.Collectors.toSet());
    }

    private static ShaderPreprocessor.Result adapted(ShaderPreprocessor.Result input, boolean vertex, FeatureProgram feature) {
        if (feature.entity()) return entityOverlay(input, vertex, feature.glint());
        if (feature.hand()) return feature.glint() ? handGlint(input, vertex) : vertex ? input : noGlint(input);
        if (feature == FeatureProgram.LINE) return vertex ? lineInputs(input) : input;
        if (feature == FeatureProgram.ARMOR_GLINT) return vertex ? glintLayer(input) : input;
        // Iris declares this constant for terrain programs that draw anything but sections.
        return feature == FeatureProgram.TERRAIN && vertex ? beforeMain(input, "const float mc_chunkFade = -1.0;\n") : input;
    }

    /** A line program widens its lines itself, from the core profile names that Iris gives it. */
    static ShaderPreprocessor.Result lineInputs(ShaderPreprocessor.Result input) {
        return withSource(input, input.source().replaceAll("\\bvaPosition\\b", "gl_Vertex.xyz").replaceAll("\\bvaNormal\\b", "gl_Normal")
                .replaceAll("\\bmodelViewMatrix\\b", "gl_ModelViewMatrix").replaceAll("\\bprojectionMatrix\\b", "gl_ProjectionMatrix"));
    }

    // Iris supplies this compatibility value for a vertex format without a normal attribute.
    static ShaderPreprocessor.Result particleNormal(ShaderPreprocessor.Result input) {
        return withSource(input, input.source().replaceAll("\\bgl_Normal\\b", "vec3(0.0, 0.0, 1.0)"));
    }

    private static final String NO_GLINT = "bool mc_hasGlint() { return false; } vec3 mc_sampleGlint() { return vec3(0.0); }";
    private static final String GLINT_VERTEX = "out vec2 urArmorGlintUv; uniform mat4 urArmorGlintTransform;";
    private static final String GLINT_VERTEX_BODY = "urArmorGlintUv = (urArmorGlintTransform * vec4(gl_MultiTexCoord0.xy, 0.0, 1.0)).xy; ";
    private static final String GLINT_FRAGMENT = "in vec2 urArmorGlintUv; uniform sampler2D glintTexture; uniform float glintAlpha;"
            + " bool mc_hasGlint() { return true; }"
            + " vec3 mc_sampleGlint() { return glintAlpha * texture(glintTexture, urArmorGlintUv).rgb; }";

    // Iris supplies mc_hasGlint/mc_sampleGlint under IRIS_INLINE_GLINT; without foil mc_hasGlint() is false.
    static ShaderPreprocessor.Result noGlint(ShaderPreprocessor.Result input) { return beforeMain(input, NO_GLINT + "\n"); }

    static ShaderPreprocessor.Result handGlint(ShaderPreprocessor.Result input, boolean vertex) {
        if (!vertex) return beforeMain(input, GLINT_FRAGMENT + "\n");
        return withSource(input, startOfMain(identityTextureMatrix(beforeMain(input, GLINT_VERTEX + "\n").source()), GLINT_VERTEX_BODY));
    }

    /** Iris puts the strength of the glint into the alpha of the vertex color. */
    static ShaderPreprocessor.Result glintLayer(ShaderPreprocessor.Result input) {
        return withSource(input, beforeMain(input, "uniform float glintAlpha;\n").source()
                .replaceAll("\\bgl_Color\\b", "vec4(gl_Color.rgb, gl_Color.a * glintAlpha)"));
    }

    /** The inline-glint variant reserves TextureMat for the animated glint; diffuse UVs keep the identity matrix. */
    private static String identityTextureMatrix(String source) {
        return source.replaceAll("\\bgl_TextureMatrix\\s*\\[\\s*0\\s*]", "mat4(1.0)");
    }

    private static ShaderPreprocessor.Result beforeMain(ShaderPreprocessor.Result input, String declarations) {
        var main = java.util.regex.Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*\\)").matcher(input.source());
        if (!main.find()) throw new IllegalArgumentException("Missing pack program entry point");
        // A program can use the declarations in functions of its own, so they go before the first of those that does.
        int at = main.start();
        var use = java.util.regex.Pattern.compile("\\bmc_(?:hasGlint|sampleGlint|chunkFade)\\b").matcher(input.source());
        if (use.find() && use.start() < at) throw new IllegalArgumentException("The pack uses an Iris addition outside its entry point");
        return withSource(input, input.source().substring(0, at) + declarations + input.source().substring(at));
    }

    private static String startOfMain(String source, String statements) {
        var body = java.util.regex.Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*\\)\\s*\\{").matcher(source);
        if (!body.find()) throw new IllegalArgumentException("Missing pack vertex entry point");
        return body.replaceFirst(java.util.regex.Matcher.quoteReplacement(body.group() + " " + statements));
    }

    /** Water only in front of what is drawn into the mask, which holds depths from 1 near to 0 far. */
    static String masked(String source) {
        var body = java.util.regex.Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*\\)\\s*\\{").matcher(source);
        if (!body.find()) throw new IllegalArgumentException("Missing entry point of the water program");
        return body.replaceFirst("uniform sampler2D " + WATER_MASK + "; void main() { if (gl_FragCoord.z >= 1.0 - texelFetch(" + WATER_MASK
                + ", ivec2(gl_FragCoord.xy), 0).r) discard;");
    }

    static ShaderPreprocessor.Result withSource(ShaderPreprocessor.Result input, String source) {
        return new ShaderPreprocessor.Result(source, input.dependencyHashes(), input.diagnostics(),
                PackPrepareProgram.hash(source.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                input.lineDirectives(), input.sourceIds(), input.statistics());
    }

    // Minecraft's ENTITY format carries per-vertex overlay coordinates. In the linked Iris entity
    // shader the overlay is fetched in the vertex stage and the straight color is interpolated.
    static ShaderPreprocessor.Result entityOverlay(ShaderPreprocessor.Result input, boolean vertex) {
        return entityOverlay(input, vertex, false);
    }

    static ShaderPreprocessor.Result entityOverlay(ShaderPreprocessor.Result input, boolean vertex, boolean armorGlint) {
        var uniform = java.util.regex.Pattern.compile("\\buniform\\s+vec4\\s+entityColor\\s*;");
        var matcher = uniform.matcher(input.source());
        if (!matcher.find()) throw new IllegalArgumentException("Missing pack entityColor declaration");
        String declaration = vertex
                ? "out vec4 entityColor; in ivec2 urEntityOverlayUv; uniform sampler2D urEntityOverlay;"
                : "in vec4 entityColor;";
        if (armorGlint) declaration += " " + (vertex ? GLINT_VERTEX : GLINT_FRAGMENT);
        else if (!vertex) declaration += " " + NO_GLINT;
        String source = matcher.replaceFirst(declaration);
        if (vertex) source = startOfMain(armorGlint ? identityTextureMatrix(source) : source,
                "vec4 sampledOverlay = texelFetch(urEntityOverlay, urEntityOverlayUv, 0);"
                        + " float overlayCoverage = 1.0 - sampledOverlay.a;"
                        + " entityColor = vec4(overlayCoverage == 0.0 ? vec3(0.0) : sampledOverlay.rgb, overlayCoverage); "
                        + (armorGlint ? GLINT_VERTEX_BODY : ""));
        return withSource(input, source);
    }

    private static Compiled compile(PackSource source, boolean precise,
                                    boolean forwardFragmentDepth, boolean trace, String name, boolean sectionOffsets) throws IOException {
        boolean opaque = name.equals(NAME) || name.equals(CUTOUT);
        boolean effect = name.equals(WEATHER) || name.equals(CLOUDS), replay = !sectionOffsets && !effect;
        var saved = SavedShaderOptions.read(source.settings());
        var macros = source.macros();
        try (var pack = ShaderPack.open(source.pack()); var preprocessor = new ShaderPreprocessor();
                var compiler = new VulkanShaderCompiler()) {
            var catalog = ShaderOptionCatalog.read(pack);
            ShaderPackPreflight.validateReferenceEnvironment(macros.values(), catalog);
            var options = catalog.apply(saved.values());
            if (options.hasErrors()) throw new IllegalArgumentException("Selected terrain program options failed: " + options.diagnostics());
            var propertyMacros = new TreeMap<>(macros.values());
            propertyMacros.putAll(ConditionalProperties.optionMacros(catalog, options));
            var properties = ConditionalProperties.read(pack, "shaders.properties", propertyMacros);
            var plan = ShaderProgramPlan.plan(ShaderPrograms.discover(pack), source.dimension().folder(), Set.of(), properties.values());
            var stages = stages(plan, source.program(opaque ? NAME : name), !opaque ? "" : name.equals(CUTOUT) ? "_cutout" : "_solid");
            String program = stages.get(ShaderPrograms.Stage.VERTEX).replaceFirst("\\.vsh$", "");
            if (!stages.get(ShaderPrograms.Stage.FRAGMENT).equals(program + ".fsh"))
                throw new IllegalArgumentException("The shaders of " + program + " have different names");
            var vertex = preprocessor.preprocess(pack, stages.get(ShaderPrograms.Stage.VERTEX), macros.values(), options.sources());
            var fragment = preprocessor.preprocess(pack, stages.get(ShaderPrograms.Stage.FRAGMENT), macros.values(), options.sources());
            if (name.equals(WATER) && Pipelines.WATER_MASK_APART) fragment = withSource(fragment, masked(fragment.source()));
            if (name.equals(CLOUDS)) vertex = beforeMain(withSource(vertex, PackCloudProgram.unpacked(vertex.source())), PackCloudProgram.DECLARATIONS);
            var directives = ShaderDirectives.parse(program + ".fsh", ShaderPrograms.Stage.FRAGMENT, fragment.source());
            var targets = targets(directives);
            if (replay && !targets.equals(trace ? TRACE_TARGETS : REPLAY_TARGETS))
                throw new IllegalArgumentException("The recorded terrain has other targets than " + targets);
            var adapter = effect ? LegacyShaderTranslator.SceneInterface.empty()
                    : new LegacyShaderTranslator.SceneInterface(Map.of("mc_chunkFade", "float"), Map.of(), Map.of());
            var translated = new LegacyShaderTranslator().packedTerrain(sectionOffsets).glRasterOrientation(!replay).translateTerrainRasterPair(program, vertex, fragment,
                    replay ? new LegacyShaderTranslator.Options(0, 0, 1, 0, 0, targets)
                            : new LegacyShaderTranslator.Options(0, 0, 1, 0, 0, targets, imageFormats(properties.values()), true, true),
                    adapter, forwardFragmentDepth);
            var packName = source.pack().getFileName().toString();
            String vertexSource = precise ? PackShadowRasterProgram.precisePosition(translated.vertexSource()) : translated.vertexSource();
            return new Compiled(pack.contentHash(), PackPrepareProgram.hash(saved.originalBytes()), translated.contract(),
                    PackShadowRasterProgram.compileStage(compiler, packName, program + ".vsh", VulkanShaderCompiler.Stage.VERTEX,
                            vertex, vertexSource, PackPrepareProgram.hash(vertexSource.getBytes(java.nio.charset.StandardCharsets.UTF_8))),
                    PackShadowRasterProgram.compileStage(compiler, packName, program + ".fsh", VulkanShaderCompiler.Stage.FRAGMENT,
                            fragment, translated.fragmentSource(), translated.fragmentHash()),
                    targets, unblended(properties.values(), program, targets), trace,
                    opaque ? TerrainMotion.of(vertex.source()) : TerrainMotion.UNKNOWN,
                    !opaque || !sectionOffsets ? Optional.empty() : Optional.of(compiler.compile(packName, program + ".mesh", VulkanShaderCompiler.Stage.MESH,
                            TerrainMeshShader.mesh(vertexSource, translated.contract().attributes()), VulkanShaderCompiler.Optimization.SIZE)),
                    !opaque || !sectionOffsets ? Optional.empty() : withoutColors(translated.fragmentSource(), translated.contract().outputs()).map(depth ->
                            compiler.compile(packName, program + ".depth", VulkanShaderCompiler.Stage.FRAGMENT, depth, VulkanShaderCompiler.Optimization.SIZE)));
        }
    }
}
