package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.compiler.ComputeShaderTranslator;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.ShaderPreprocessor;
import dev.unifiedrenderer.compiler.ShaderResourceUsage;
import dev.unifiedrenderer.compiler.SpirvReflection;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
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
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Compiles and resolves the selected colored-light compute pass from the external pack. */
public final class PackShadowComputeProgram {
    private static final String NAME = "shadowcomp";
    /** The Overworld program, which the recorded replays belong to. */
    public static final String PROGRAM = "world0/shadowcomp.csh";
    public static final String VOXEL = "voxel_img", LIGHT_A = "floodfill_img", LIGHT_B = "floodfill_img_copy";
    /** Complementary r5.10 packs more into the number of a block than earlier releases. */
    private static final Set<PackStoragePlan.Format> BLOCK_NUMBERS = Set.of(PackStoragePlan.Format.R16_UINT, PackStoragePlan.Format.R32_UINT);
    /** What the light pass of the recorded comparisons reads. The one of the selected pack says itself what it needs, see {@link Compiled#uniformNames}. */
    public static final Set<String> CAMERA_UNIFORMS = Set.of(
            "cameraPosition", "previousCameraPosition", "gbufferModelViewInverse", "gbufferProjectionInverse", "framemod2");
    /** Read by the End only, for its moving flash. */
    public static final String NOISE = "noisetex";
    /** What every light pass binds. */
    private static final Map<String, String> TYPES = Map.of("voxel_sampler", "usampler3D",
            "floodfill_sampler", "sampler3D", "floodfill_sampler_copy", "sampler3D",
            LIGHT_A, "image3D", LIGHT_B, "image3D");

    /** @param groups the dispatch, which covers the light volume with work groups of {@code localSize} */
    public record Compiled(String packName, String shaderTreeSha256, String settingsSha256, String macrosSha256,
                           String preprocessedSha256, String translatedSha256, byte[] spirv,
                           LegacyShaderTranslator.UniformBlock uniforms, Map<String, ComputeShaderTranslator.Resource> descriptors,
                           Map<String, PackStoragePlan.Image> images, Map<String, String> savedOptions,
                           ShaderDirectives.Int3 groups, ShaderDirectives.Int3 localSize) {
        public Compiled {
            spirv = spirv.clone();
            descriptors = Map.copyOf(descriptors);
            images = Map.copyOf(images);
            savedOptions = Map.copyOf(savedOptions);
        }
        @Override public byte[] spirv() { return spirv.clone(); }
        public Set<String> uniformNames() { return names(uniforms); }
    }

    private PackShadowComputeProgram() {}

    /** @return null when the pack does not propagate light with these settings */
    public static Compiled compile(PackSource input) throws IOException {
        String name = input.program(NAME), program = name + ".csh";
        var settingsPath = input.settings();
        var saved = SavedShaderOptions.read(settingsPath);
        var environment = input.macros();
        try (var pack = ShaderPack.open(input.pack()); var preprocessor = new ShaderPreprocessor();
             var compiler = new VulkanShaderCompiler()) {
            String tree = pack.contentHash();
            var catalog = ShaderOptionCatalog.read(pack);
            ShaderPackPreflight.validateReferenceEnvironment(environment.values(), catalog);
            var options = catalog.apply(saved.values());
            require(!options.hasErrors(), "Selected shader settings failed: " + options.diagnostics());
            var propertiesMacros = new TreeMap<>(environment.values());
            propertiesMacros.putAll(ConditionalProperties.optionMacros(catalog, options));
            var properties = ConditionalProperties.read(pack, "shaders.properties", propertiesMacros);
            var selection = ShaderProgramPlan.plan(ShaderPrograms.discover(pack), input.dimension().folder(), Set.of(), properties.values());
            var pass = selection.passes().stream().filter(item -> item.name().equals(name)).findFirst().orElse(null);
            if (pass == null || pass.graphics().isEmpty() && pass.computes().isEmpty()) return null;
            // Only the shadow program fills the grid of blocks that this pass spreads light from. With shadows off the grid is
            // empty, and the packs then declare a pass that does not even fit it.
            if (!castsShadows(selection, input.program("shadow"))) return null;
            require(pass.graphics().isEmpty() && pass.computes().size() == 1
                    && program.equals(pass.computes().getFirst().resource()), "Expected the selected compute-only shadowcomp pass");
            var storage = PackStoragePlan.compile(properties.values(), 1, 1);
            var images = new TreeMap<String, PackStoragePlan.Image>();
            images.put(VOXEL, image(properties, storage, VOXEL, "voxel_sampler", BLOCK_NUMBERS, true));
            images.put(LIGHT_A, image(properties, storage, LIGHT_A, "floodfill_sampler", Set.of(PackStoragePlan.Format.RGBA16_SFLOAT), false));
            images.put(LIGHT_B, image(properties, storage, LIGHT_B, "floodfill_sampler_copy", Set.of(PackStoragePlan.Format.RGBA16_SFLOAT), false));
            var formats = new TreeMap<String, String>();
            storage.images().forEach((image, spec) -> formats.put(image, spec.internalFormat().toLowerCase(java.util.Locale.ROOT)));
            var expanded = preprocessor.preprocess(pack, program, environment.values(), options.sources());
            var translated = new ComputeShaderTranslator().translate(program, expanded, new ComputeShaderTranslator.Options(0, 0, 1, formats));
            var dispatch = translated.contract().dispatch();
            var volume = images.get(LIGHT_A);
            var groups = dispatch.workGroups();
            var local = dispatch.localSize();
            require(dispatch.dispatchMode() == ShaderDirectives.DispatchMode.FIXED && groups.x() * local.x() == volume.width()
                    && groups.y() * local.y() == volume.height() && groups.z() * local.z() == volume.depth()
                    && images.values().stream().allMatch(image -> image.width() == volume.width() && image.height() == volume.height()
                            && image.depth() == volume.depth()), "Selected shadowcomp does not cover the exact light volume");
            String packName = input.pack().getFileName().toString();
            byte[] spirv = compiler.compile(packName, program, VulkanShaderCompiler.Stage.COMPUTE,
                    translated.source(), VulkanShaderCompiler.Optimization.SIZE).spirv();
            var usage = ShaderResourceUsage.inspect(spirv);
            var uniforms = ShaderResourceUsage.requiredUniforms(translated.contract().uniformBlock(), UniformLayout.OPTIMIZED_SUBSET, usage);
            var descriptors = activeDescriptors(translated.contract(), usage, uniforms);
            require(tree.equals(pack.contentHash()) && Arrays.equals(saved.originalBytes(), Files.readAllBytes(settingsPath)), "Shadowcomp source inputs changed during compilation");
            var savedOptions = new TreeMap<>(options.appliedOverrides());
            savedOptions.remove("AAA_THIS_IS_A_EUPHORIA_PATCHES_SETTINGS_FILE");
            savedOptions.remove("AAB_FOR_EUPHORIA_PATCHES_VERSION_1_10_5");
            return new Compiled(packName, tree, PackPrepareProgram.hash(saved.originalBytes()), PackPrepareProgram.hash(environment.originalBytes()),
                    expanded.outputHash(), translated.translatedSha256(), spirv, uniforms, descriptors, images, savedOptions, groups, local);
        }
    }

    static boolean castsShadows(ShaderProgramPlan.Plan plan, String shadow) {
        var scene = plan.scenePrograms().get(shadow);
        return scene != null && scene.graphics().isPresent();
    }

    public static byte[] encode(Compiled program, Map<String, float[]> values) {
        var supplied = new LinkedHashMap<String, UniformBlockWriter.Value>();
        values.forEach((name, value) -> supplied.put(name, UniformBlockWriter.floats(value)));
        return encodeValues(program, supplied);
    }

    public static byte[] encodeValues(Compiled program, Map<String, UniformBlockWriter.Value> values) {
        require(values.keySet().equals(program.uniformNames()), "Expected exactly the uniforms of the light pass");
        var writer = new UniformBlockWriter(program.uniforms());
        writer.update(values);
        return writer.copyBytes();
    }

    private static Set<String> names(LegacyShaderTranslator.UniformBlock uniforms) {
        return uniforms.members().stream().map(LegacyShaderTranslator.UniformMember::name).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static PackStoragePlan.Image image(ConditionalProperties.Result properties, PackStoragePlan.Plan storage, String name,
                                               String sampler, Set<PackStoragePlan.Format> formats, boolean frameClear) {
        var image = storage.images().get(name);
        require(!properties.duplicateKeys().contains("image." + name) && image != null && formats.contains(image.format())
                && image.samplerName().orElse("").equals(sampler) && image.threeDimensional() && !image.relative()
                && image.clearEveryFrame() == frameClear,
                "Selected image contract differs for " + name);
        return image;
    }

    private static Map<String, ComputeShaderTranslator.Resource> activeDescriptors(ComputeShaderTranslator.Contract contract,
                                                                                   ShaderResourceUsage.Analysis usage,
                                                                                   LegacyShaderTranslator.UniformBlock uniforms) {
        var result = new TreeMap<String, ComputeShaderTranslator.Resource>();
        int uniformBlocks = 0;
        for (var active : usage.active()) {
            var actual = active.declaration();
            require(actual.descriptorSet() != null && actual.descriptorSet() == 0 && actual.binding() != null,
                    "Shadowcomp uses an unexpected descriptor layout");
            if (actual.kind() == SpirvReflection.Kind.UNIFORM_BUFFER) {
                require(actual.name().equals(uniforms.name()) && actual.binding() == uniforms.binding(), "Shadowcomp uses an unknown uniform block");
                uniformBlocks++;
                continue;
            }
            var expected = contract.resources().stream().filter(item -> item.name().equals(actual.name())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Shadowcomp uses an unrecognized resource: " + actual.name()));
            boolean storage = actual.kind() == SpirvReflection.Kind.STORAGE_IMAGE;
            require((storage || actual.kind() == SpirvReflection.Kind.SAMPLED_IMAGE)
                    && expected.kind() == (storage ? ComputeShaderTranslator.Kind.STORAGE_IMAGE : ComputeShaderTranslator.Kind.SAMPLER)
                    && actual.binding() == expected.binding() && expected.descriptorSet() == 0
                    && expected.type().equals(expected.name().equals(NOISE) ? "sampler2D" : TYPES.get(expected.name())) && actual.type().arrayDimensions().isEmpty()
                    && (!storage || "rgba16f".equals(expected.imageFormat()) && expected.access() == ComputeShaderTranslator.Access.WRITE_ONLY),
                    "Shadowcomp descriptor shape differs for " + expected.name());
            require(result.put(expected.name(), expected) == null, "Duplicate reflected shadowcomp descriptor");
        }
        var images = new java.util.TreeSet<>(result.keySet());
        images.remove(NOISE);
        require(uniformBlocks == 1 && images.equals(TYPES.keySet()), "Shadowcomp active image interface differs");
        return result;
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }
}
