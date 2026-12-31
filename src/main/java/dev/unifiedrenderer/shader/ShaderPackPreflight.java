package dev.unifiedrenderer.shader;

import com.google.gson.GsonBuilder;
import dev.unifiedrenderer.compiler.ShaderPreprocessor;
import dev.unifiedrenderer.shader.config.ConditionalProperties;
import dev.unifiedrenderer.shader.config.ShaderPackConfiguration;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.options.ShaderOptionCatalog;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Read-only source audit. Does not compile, execute, select shaderpacks in Minecraft, or alter settings. */
public final class ShaderPackPreflight {
    private ShaderPackPreflight() { }

    public static void main(String[] args) throws Exception {
        if (args.length < 2 || args.length > 4) throw new IllegalArgumentException(
                "Usage: ShaderPackPreflight packPath output.json [savedOptions.txt|-] [explicitReferenceMacros.properties|-]");
        Path input = Path.of(args[0]).toAbsolutePath().normalize(), target = Path.of(args[1]).toAbsolutePath().normalize();
        Path savedPath = args.length > 2 && !args[2].equals("-") ? Path.of(args[2]).toAbsolutePath().normalize() : null;
        Path macrosPath = args.length > 3 && !args[3].equals("-") ? Path.of(args[3]).toAbsolutePath().normalize() : null;
        // A report can never overwrite its inputs or be written inside the pack being inspected.
        Path realInput = input.toRealPath();
        Path realParent = target.getParent().toRealPath();
        Path realTarget = realParent.resolve(target.getFileName());
        if ((Files.isDirectory(realInput) && realTarget.startsWith(realInput)) || realTarget.equals(realInput)
                || (savedPath != null && realTarget.equals(savedPath.toRealPath()))
                || (macrosPath != null && realTarget.equals(macrosPath.toRealPath())) || Files.exists(target))
            throw new IllegalArgumentException("Report must be a new file outside all shader inputs");
        Map<String, String> saved = savedPath == null ? Map.of() : SavedShaderOptions.read(savedPath).values();
        Map<String, String> environment = macrosPath == null ? Map.of() : SavedShaderOptions.read(macrosPath).values();
        var report = new LinkedHashMap<String, Object>();
        report.put("schemaVersion", 1);
        report.put("scope", "Source preprocessing only; no shader translation, rendering, visual or performance validation");
        report.put("unifiedRendererActive", false);
        report.put("runtimeShaderExecutionImplemented", false);
        report.put("environmentMode", macrosPath == null ? "NO_ENVIRONMENT_MACROS" : "EXPLICIT_REFERENCE_MACROS_NOT_RUNTIME_CAPABILITY_CLAIMS");
        report.put("referenceEnvironment", environment);
        report.put("pack", input.toString());
        try (ShaderPack pack = ShaderPack.open(input); ShaderPreprocessor preprocessor = new ShaderPreprocessor()) {
            String before = pack.contentHash();
            report.put("shaderTreeHashBefore", before);
            ShaderOptionCatalog catalog = ShaderOptionCatalog.read(pack);
            validateReferenceEnvironment(environment, catalog);
            var applied = catalog.apply(saved);
            report.put("optionCount", catalog.options().size());
            report.put("conflictedOptions", catalog.conflictedNames());
            report.put("optionDiscoveryDiagnostics", catalog.diagnostics());
            report.put("savedOverrides", applied.preservedOverrides());
            report.put("appliedOverrides", applied.appliedOverrides());
            report.put("optionApplicationDiagnostics", applied.diagnostics());
            if (applied.hasErrors()) throw new IllegalArgumentException("Saved options contain rejected values: " + applied.diagnostics());
            var macros = new TreeMap<>(environment);
            for (var entry : ConditionalProperties.optionMacros(catalog, applied).entrySet()) {
                if (macros.containsKey(entry.getKey())) throw new IllegalArgumentException("Reference environment collides with option " + entry.getKey());
                macros.put(entry.getKey(), entry.getValue());
            }
            var original = ShaderMetadata.read(pack);
            var effective = ConditionalProperties.read(pack, "shaders.properties", macros);
            var booleanOptions = new HashSet<String>();
            for (var option : catalog.options().values())
                if (option.kind() == ShaderOptionCatalog.Kind.BOOLEAN_DEFINE || option.kind() == ShaderOptionCatalog.Kind.BOOLEAN_CONST)
                    booleanOptions.add(option.name());
            var config = ShaderPackConfiguration.parse(effective.values(), original.textualProperties(), booleanOptions);
            report.put("effectivePropertyCount", effective.values().size());
            report.put("effectivePropertyDuplicateKeys", effective.duplicateKeys());
            report.put("effectivePropertyWarnings", effective.warnings());
            report.put("profileNames", config.profiles().keySet());
            report.put("rejectedProfiles", config.rejectedProfiles());
            report.put("screenCount", config.screens().size());
            report.put("sliderCount", config.sliders().size());
            report.put("configurationDiagnostics", config.diagnostics());
            report.put("requiredFeatures", config.requiredFeatures());
            report.put("optionalFeatures", config.optionalFeatures());
            report.put("currentRendererFeatureSelection", config.selectFeatures(Set.of()));
            var stages = new ArrayList<Map<String, Object>>();
            int successful = 0;
            for (var program : ShaderPrograms.discover(pack).programs()) for (var entry : program.stages().entrySet()) {
                var stage = new LinkedHashMap<String, Object>();
                stage.put("resource", entry.getValue()); stage.put("stage", entry.getKey().name());
                try {
                    var result = preprocessor.preprocess(pack, entry.getValue(), environment, applied.sources());
                    stage.put("status", "PASS"); stage.put("outputSha256", result.outputHash());
                    stage.put("outputCharacters", result.source().length()); stage.put("dependencies", result.dependencyHashes());
                    stage.put("diagnostics", result.diagnostics()); successful++;
                } catch (Exception error) {
                    stage.put("status", "FAIL"); stage.put("diagnostic", error.getMessage());
                }
                stages.add(stage);
            }
            String after = pack.contentHash();
            report.put("shaderTreeHashAfter", after);
            report.put("inputsUnchanged", before.equals(after));
            report.put("stageCount", stages.size()); report.put("stagesPassed", successful);
            report.put("sourcePreprocessingPassed", !stages.isEmpty() && successful == stages.size() && before.equals(after));
            if (stages.isEmpty()) report.put("sourcePreprocessingStatus", "NOT_RUN_NO_RECOGNIZED_STAGES");
            report.put("stages", stages);
        }
        String json = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(report) + "\n";
        Files.writeString(target, json, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        System.out.println("Wrote source-only shader preflight report: " + target);
        System.out.println("Stages passed: " + report.get("stagesPassed") + "/" + report.get("stageCount")
                + "; runtime shader execution remains unimplemented.");
    }

    public static void validateReferenceEnvironment(Map<String, String> environment, ShaderOptionCatalog catalog) {
        for (String name : environment.keySet())
            if (catalog.options().containsKey(name) || catalog.conflictedNames().contains(name))
                throw new IllegalArgumentException("Reference environment collides with shader option " + name);
    }
}
