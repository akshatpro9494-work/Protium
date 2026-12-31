package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.ShaderPreprocessor;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import dev.unifiedrenderer.shader.ShaderDirectives;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.ShaderPackPreflight;
import dev.unifiedrenderer.shader.ShaderPrograms;
import dev.unifiedrenderer.shader.config.ConditionalProperties;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Actual sky sources and stage constants of one dimension. */
public final class PackOverworldSkyProgram {
    public enum Draw {
        HORIZON(false), SKY(false), SUNSET(false), SUN(true), MOON(true), STARS(false), VOID(false),
        END_SKY(true), END_FLASH(true);

        private final boolean textured;
        Draw(boolean textured) { this.textured = textured; }
        public boolean textured() { return textured; }
    }

    public record Program(LegacyShaderTranslator.Contract contract, PackPrepareProgram.Stage vertex,
                          PackPrepareProgram.Stage fragment, List<Integer> targets, java.util.Set<Integer> unblended) {}

    public record Compiled(String tree, String settings, Program basic, Program textured, Map<Draw, Integer> stages,
                           boolean sun, boolean moon, boolean stars, boolean skyDisc) {
        public Compiled { stages = Map.copyOf(stages); }
        public Program program(Draw draw) { return draw.textured() ? textured : basic; }
    }

    private PackOverworldSkyProgram() {}

    public static Compiled compile(PackSource source) throws IOException {
        var saved = SavedShaderOptions.read(source.settings());
        var macros = source.macros().values();
        try (var pack = ShaderPack.open(source.pack()); var preprocessor = new ShaderPreprocessor();
             var compiler = new VulkanShaderCompiler()) {
            var catalog = ShaderOptionCatalog.read(pack);
            ShaderPackPreflight.validateReferenceEnvironment(macros, catalog);
            var options = catalog.apply(saved.values());
            if (options.hasErrors()) throw new IllegalArgumentException("Invalid sky options: " + options.diagnostics());
            var propertyMacros = new TreeMap<>(macros);
            propertyMacros.putAll(ConditionalProperties.optionMacros(catalog, options));
            var properties = ConditionalProperties.read(pack, "shaders.properties", propertyMacros).values();
            var stages = new java.util.EnumMap<Draw, Integer>(Draw.class);
            for (Draw draw : Draw.values()) stages.put(draw, Integer.parseInt(macros.get("MC_RENDER_STAGE_" + switch (draw) {
                // Iris sets no phase of its own for these.
                case HORIZON, END_SKY, END_FLASH -> Draw.SKY.name();
                default -> draw.name();
            })));
            var basic = program(source, pack, preprocessor, compiler, options.sources(), macros, properties, "gbuffers_skybasic");
            var textured = program(source, pack, preprocessor, compiler, options.sources(), macros, properties, "gbuffers_skytextured");
            return new Compiled(pack.contentHash(), PackPrepareProgram.hash(saved.originalBytes()), basic, textured,
                    stages, enabled(properties, "sun"), enabled(properties, "moon"),
                    enabled(properties, "stars"), enabled(properties, "sky"));
        }
    }

    private static boolean enabled(Map<String, String> properties, String name) {
        return switch (properties.getOrDefault(name, "true")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid sky directive " + name);
        };
    }

    private static Program program(PackSource source, ShaderPack pack, ShaderPreprocessor preprocessor,
                                   VulkanShaderCompiler compiler, Map<String, String> options,
                                   Map<String, String> macros, Map<String, String> properties, String name) throws IOException {
        String base = source.program(name);
        var vertex = preprocessor.preprocess(pack, base + ".vsh", macros, options);
        var fragment = preprocessor.preprocess(pack, base + ".fsh", macros, options);
        var targets = PackTerrainSceneProgram.targets(ShaderDirectives.parse(base + ".fsh", ShaderPrograms.Stage.FRAGMENT, fragment.source()));
        var translated = new LegacyShaderTranslator().glRasterOrientation(true).translateTerrainRasterPair(base, vertex, fragment,
                new LegacyShaderTranslator.Options(0, 0, 1, 0, 0, targets, PackTerrainSceneProgram.imageFormats(properties)), LegacyShaderTranslator.SceneInterface.empty());
        var packName = source.pack().getFileName().toString();
        return new Program(translated.contract(),
                PackShadowRasterProgram.compileStage(compiler, packName, base + ".vsh", VulkanShaderCompiler.Stage.VERTEX,
                        vertex, translated.vertexSource(), translated.vertexHash()),
                PackShadowRasterProgram.compileStage(compiler, packName, base + ".fsh", VulkanShaderCompiler.Stage.FRAGMENT,
                        fragment, translated.fragmentSource(), translated.fragmentHash()),
                targets, PackTerrainSceneProgram.unblended(properties, base, targets));
    }
}
