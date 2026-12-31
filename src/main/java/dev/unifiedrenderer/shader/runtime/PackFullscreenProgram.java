package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.ShaderPreprocessor;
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
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Compiles an enabled Overworld fullscreen pair against the measured Iris environment. */
public final class PackFullscreenProgram {
    public record Compiled(String treeHash, String settingsHash, LegacyShaderTranslator.Contract contract,
                           PackPrepareProgram.Stage vertex, PackPrepareProgram.Stage fragment, Set<String> fetchOnlySamplers) {}

    private PackFullscreenProgram() {}

    public static Compiled compile(PackSource source, String name) throws IOException {
        return compile(source, name, LegacyShaderTranslator.GL_RASTER_ORIENTATION);
    }

    public static Compiled compile(PackSource source, String name, boolean glRaster) throws IOException {
        return find(source, name, glRaster).orElseThrow(() -> new IllegalArgumentException("No enabled fullscreen pass " + source.program(name)));
    }

    /** Empty when the pack has no such pass in this dimension or its options turn it off. */
    public static Optional<Compiled> find(PackSource source, String name, boolean glRaster) throws IOException {
        var options = SavedShaderOptions.read(source.settings());
        var macros = source.macros().values();
        try (var pack = ShaderPack.open(source.pack()); var pp = new ShaderPreprocessor(); var vk = new VulkanShaderCompiler()) {
            var catalog = ShaderOptionCatalog.read(pack);
            ShaderPackPreflight.validateReferenceEnvironment(macros, catalog);
            var selectedOptions = catalog.apply(options.values());
            if (selectedOptions.hasErrors()) throw new IllegalArgumentException(selectedOptions.diagnostics().toString());
            var propertyMacros = new TreeMap<>(macros);
            propertyMacros.putAll(ConditionalProperties.optionMacros(catalog, selectedOptions));
            var properties = ConditionalProperties.read(pack, "shaders.properties", propertyMacros).values();
            var plan = ShaderProgramPlan.plan(ShaderPrograms.discover(pack), source.dimension().folder(), Set.of(), properties);
            var selected = plan.passes().stream().filter(item -> item.name().equals(source.program(name))).findFirst();
            if (selected.isEmpty()) return Optional.empty();
            var pass = selected.get();
            if (!pass.computes().isEmpty()) throw new IllegalArgumentException("Compute companions need separate capture and execution");
            var pair = pass.graphics().orElseThrow().stages();
            var vs = pair.get(ShaderPrograms.Stage.VERTEX);
            var fs = pair.get(ShaderPrograms.Stage.FRAGMENT);
            if (vs == null || fs == null || pair.size() != 2) throw new IllegalArgumentException("Expected vertex and fragment stages");
            var vertex = pp.preprocess(pack, vs, macros, selectedOptions.sources());
            var fragment = pp.preprocess(pack, fs, macros, selectedOptions.sources());
            fragment = PackTerrainSceneProgram.withSource(fragment, PackInputRules.centerDepthAsImage(fragment.source()));
            if (TracedReflections.active()) fragment = PackTerrainSceneProgram.withSource(fragment, TracedReflections.apply(fragment.source()));
            var routes = ShaderDirectives.parse(fs, ShaderPrograms.Stage.FRAGMENT, fragment.source());
            if (routes.hasErrors()) throw new IllegalArgumentException(routes.diagnostics().toString());
            boolean prepare = pass.family() == ShaderProgramPlan.Family.PREPARE;
            if (prepare && (!name.equals("prepare") || routes.explicitRenderTargets()))
                throw new IllegalArgumentException("Expected the storage-only prepare shader");
            List<Integer> targets = prepare ? List.of() : PackTerrainSceneProgram.targets(routes);
            var imageFormats = PackTerrainSceneProgram.imageFormats(properties);
            var translated = new LegacyShaderTranslator().glRasterOrientation(glRaster).translatePair(pass.name(), vertex, fragment,
                    new LegacyShaderTranslator.Options(0, 0, 1, 0, 0, targets, imageFormats, true, !prepare));
            var packName = source.pack().getFileName().toString();
            var fetchOnly = new java.util.TreeSet<String>();
            for (var sampler : translated.contract().samplers()) {
                if (sampler.type().glslType().equals("sampler2D") &&
                        fetchOnly(sampler.name(), translated.vertexSource()) && fetchOnly(sampler.name(), translated.fragmentSource()))
                    fetchOnly.add(sampler.name());
            }
            String vertexSource = translated.vertexSource(), fragmentSource = translated.fragmentSource();
            if (Boolean.getBoolean("unifiedrenderer.passBoundaryShadowSwizzleControl")) {
                vertexSource = shadowComponentControl(vertexSource, fetchOnly);
                fragmentSource = shadowComponentControl(fragmentSource, fetchOnly);
            }
            return Optional.of(new Compiled(pack.contentHash(), PackPrepareProgram.hash(options.originalBytes()), translated.contract(),
                    PackShadowRasterProgram.compileStage(vk, packName, vs, VulkanShaderCompiler.Stage.VERTEX,
                            vertex, vertexSource, hashSource(vertexSource)),
                    PackShadowRasterProgram.compileStage(vk, packName, fs, VulkanShaderCompiler.Stage.FRAGMENT,
                            fragment, fragmentSource, hashSource(fragmentSource)), Set.copyOf(fetchOnly)));
        }
    }

    private static String hashSource(String source) {
        return PackPrepareProgram.hash(source.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    // Isolated sensitivity test. The comparison result is already scalar. Apply RRR1 to its legacy
    // vector form and to direct raw shadow fetches, while keeping the recorded depth image bytes.
    static String shadowComponentControl(String source, Set<String> fetchOnly) {
        String result = source.replace("return vec4(texture(s,p));", "return vec4(vec3(texture(s,p)),1.0);")
                .replace("return vec4(texture(s,p,bias));", "return vec4(vec3(texture(s,p,bias)),1.0);");
        boolean changed = false;
        for (String name : List.of("shadowtex0", "shadowtex1")) {
            if (!fetchOnly.contains(name)) continue;
            String patched = result.replaceAll("\\btexelFetch\\s*\\(\\s*" + name + "\\b", "urControlShadowFetch(" + name);
            changed |= !patched.equals(result);
            result = patched;
        }
        if (!changed) return result;
        int header = result.indexOf('\n') + 1;
        return result.substring(0, header)
                + "vec4 urControlShadowFetch(sampler2D s, ivec2 p, int l){return vec4(vec3(texelFetch(s,p,l).r),1.0);}\n"
                + result.substring(header);
    }

    // An unknown expression, including a function argument or alias, makes this check fail closed.
    static boolean fetchOnly(String name, String source) {
        String word = "\\b" + Pattern.quote(name) + "\\b";
        String allowed = "\\b(?:sampler2D\\s+|(?:texelFetch|textureSize)\\s*\\(\\s*)" + word;
        String withoutComments = source.replaceAll("(?s:/\\*.*?\\*/)|(?m://[^\\r\\n]*)", "");
        return !Pattern.compile(word).matcher(withoutComments.replaceAll(allowed, "")).find();
    }
}
