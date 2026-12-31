package dev.unifiedrenderer.shader.runtime;

import com.google.gson.Gson;
import com.mojang.renderpearl.api.GpuFormat;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.ColorClear;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.HistoryPolicy;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.ResourceSpec;
import dev.unifiedrenderer.shader.ShaderDirectives;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Shadow map targets, from the pack's directives or from a measurement of the isolated Iris pipeline. */
public final class PackShadowTargetPlan {
    private static final int GL_RGBA8 = 0x8058, GL_DEPTH_COMPONENT32F = 0x8cac;
    private static final int GL_LINEAR = 0x2601, GL_CLAMP_TO_EDGE = 0x812f;
    private static final int GL_COMPARE_REF_TO_TEXTURE = 0x884e, GL_LEQUAL = 0x0203;
    private static final int GL_SAMPLER_2D = 0x8b5e, GL_SAMPLER_2D_SHADOW = 0x8b62;
    private static final Set<String> SCENARIOS = Set.of("day", "night", "nether", "end");
    private static final long MAX_REFERENCE_BYTES = 128 * 1024;
    public static final String ALL_DEPTH = "shadowtex0", OPAQUE_DEPTH = "shadowtex1";
    public static final double DEPTH_CLEAR = 1;

    public record ColorTarget(int index, ColorClear clear) {
        public ColorTarget { Objects.requireNonNull(clear, "shadow color clear"); }
        public String id() { return "shadowcolor" + index; }
    }

    private final int resolution;
    private final List<ColorTarget> colors;
    private final List<ResourceSpec> resources;
    private final String referenceSha256, packName, savedOptionsSha256;

    private PackShadowTargetPlan(int resolution, List<ColorTarget> colors, String referenceSha256, String packName, String savedOptionsSha256) {
        this.resolution = resolution;
        this.colors = List.copyOf(colors);
        this.referenceSha256 = referenceSha256;
        this.packName = packName;
        this.savedOptionsSha256 = savedOptionsSha256;
        var specs = new ArrayList<ResourceSpec>();
        specs.add(new ResourceSpec(ALL_DEPTH, GpuFormat.D32_FLOAT, resolution, resolution, 1, HistoryPolicy.TRANSIENT));
        specs.add(new ResourceSpec(OPAQUE_DEPTH, GpuFormat.D32_FLOAT, resolution, resolution, 1, HistoryPolicy.TRANSIENT));
        for (var color : colors) specs.add(new ResourceSpec(color.id(), GpuFormat.RGBA8_UNORM, resolution, resolution, 1, HistoryPolicy.TRANSIENT));
        resources = List.copyOf(specs);
    }

    public int resolution() { return resolution; }
    public List<ColorTarget> colors() { return colors; }
    public List<ResourceSpec> resources() { return resources; }
    /** Hash of the Iris measurement, or null for a plan made from directives. */
    public String referenceSha256() { return referenceSha256; }
    public String packName() { return packName; }
    public String savedOptionsSha256() { return savedOptionsSha256; }

    /** Iris always creates the first two shadow colours; its defaults are RGBA8, cleared to white every frame. */
    static PackShadowTargetPlan fromDirectives(String packName, String settingsSha256, int resolution, List<ShaderDirectives.Result> visited) {
        require(resolution >= 1 && resolution <= 8192, "Unsupported shadow map resolution " + resolution);
        var clears = new java.util.TreeMap<>(Map.of(0, new ColorClear(1, 1, 1, 1), 1, new ColorClear(1, 1, 1, 1)));
        for (var source : visited) source.buffers().forEach((name, settings) -> {
            if (!name.startsWith("shadowcolor")) return;
            var format = settings.format();
            require((format == null || format == ShaderDirectives.TextureFormat.RGBA || format == ShaderDirectives.TextureFormat.RGBA8)
                    && !Boolean.FALSE.equals(settings.clear()) && !Boolean.TRUE.equals(settings.mipmap()),
                    "Unsupported " + name + " directive in " + source.resource() + ": " + settings);
            int index = Integer.parseInt(name.substring("shadowcolor".length()));
            var color = settings.clearColor();
            if (color != null) clears.put(index, new ColorClear(color.x(), color.y(), color.z(), color.w()));
            else clears.putIfAbsent(index, new ColorClear(1, 1, 1, 1));
        });
        return new PackShadowTargetPlan(resolution, clears.entrySet().stream()
                .map(entry -> new ColorTarget(entry.getKey(), entry.getValue())).toList(), null, packName, settingsSha256);
    }

    /** True when both plans allocate and clear the same targets for the same saved options. */
    public boolean sameTargets(PackShadowTargetPlan other) {
        return resolution == other.resolution && colors.equals(other.colors) && resources.equals(other.resources)
                && savedOptionsSha256.equals(other.savedOptionsSha256);
    }

    public static PackShadowTargetPlan read(Path path, String requestedHash) throws IOException {
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) <= MAX_REFERENCE_BYTES,
                "Missing or oversized isolated shadow target report");
        byte[] bytes = Files.readAllBytes(path);
        String hash = PackPrepareProgram.hash(bytes);
        require(bytes.length <= MAX_REFERENCE_BYTES && hash.equals(requestedHash), "Shadow target reference hash differs");
        var reference = new Gson().fromJson(new String(bytes, StandardCharsets.UTF_8), Reference.class);
        require(reference != null && "PASS".equals(reference.status()) && !reference.controlsLocked()
                && reference.packName() != null && !reference.packName().isBlank()
                && reference.originalSettingsSha256() != null && reference.originalSettingsSha256().matches("[0-9a-f]{64}")
                && reference.samples() != null && reference.samples().size() == SCENARIOS.size(), "Missing complete isolated Iris shadow target evidence");
        var scenarios = new java.util.HashSet<String>();
        PackShadowTargetPlan result = null;
        for (var sample : reference.samples()) {
            require(SCENARIOS.contains(sample.scenario()) && scenarios.add(sample.scenario()) && "OpenGL".equals(sample.backend())
                    && sample.referenceZeroToOneDepth() && sample.shadowPolicy() != null, "Unexpected Iris shadow scenario, backend or clip convention");
            var targets = sample.shadowTargets();
            int size = sample.shadowPolicy().resolution();
            require(size >= 1 && size <= 8192 && targets != null && targets.allocated() && targets.resolution() == size
                    && targets.allDepthMipLevels() == 1 && targets.opaqueDepthMipLevels() == 1, "Unexpected shadow target extent, allocation or mip chain");
            texture(targets.allDepth(), size, GL_DEPTH_COMPONENT32F);
            texture(targets.opaqueDepth(), size, GL_DEPTH_COMPONENT32F);
            sampler(targets.allDepthSampler(), true);
            sampler(targets.opaqueDepthSampler(), true);
            var colors = sample.shadowColorClearValues();
            require(targets.colors() != null && targets.colors().size() == 2 && colors != null,
                    "Expected the selected pack's two initialized shadow colors");
            var selected = new ArrayList<ColorTarget>();
            for (int index = 0; index < targets.colors().size(); index++) {
                var color = targets.colors().get(index);
                require(color.index() == index && ("RGBA".equals(color.declaredFormat()) || "RGBA8".equals(color.declaredFormat()))
                        && color.clearedEachFrame() && !color.flipped(), "Unexpected shadow color format, clear or initial side");
                texture(color.main(), size, GL_RGBA8);
                texture(color.alternate(), size, GL_RGBA8);
                sampler(color.mainSampler(), false);
                sampler(color.alternateSampler(), false);
                var clear = colors.get(index);
                require(clear != null && clear.size() == 4, "Missing actual shadow color clear for " + index);
                selected.add(new ColorTarget(index, new ColorClear(clear.get(0), clear.get(1), clear.get(2), clear.get(3))));
            }
            if (!sample.scenario().equals("nether")) {
                var samplers = sample.compositeShadowSamplers();
                require(samplers != null && samplers.keySet().equals(Set.of(ALL_DEPTH, OPAQUE_DEPTH, "shadowcolor0", "shadowcolor1")),
                        "Incomplete active composite shadow sampler evidence");
                sampledTypes(samplers.get(ALL_DEPTH), Set.of(GL_SAMPLER_2D, GL_SAMPLER_2D_SHADOW), true);
                sampledTypes(samplers.get(OPAQUE_DEPTH), Set.of(GL_SAMPLER_2D_SHADOW), true);
                for (var color : selected) sampledTypes(samplers.get(color.id()), Set.of(GL_SAMPLER_2D), false);
            }
            if (result == null) result = new PackShadowTargetPlan(size, selected, hash, reference.packName(), reference.originalSettingsSha256());
            else require(result.resolution() == size && result.colors().equals(selected), "Selected dimensions disagree on shadow target layout");
        }
        return Objects.requireNonNull(result, "No shadow target sample");
    }

    private static void texture(Texture texture, int size, int format) {
        require(texture != null && texture.width() == size && texture.height() == size && texture.glLevel1Width() == 0
                && texture.glInternalFormat() == format, "Observed shadow texture differs from its exact format, extent or mip count");
    }

    private static void sampler(Sampler sampler, boolean compare) {
        require(sampler != null && sampler.glMinFilter() == GL_LINEAR && sampler.glMagFilter() == GL_LINEAR
                && sampler.glWrapS() == GL_CLAMP_TO_EDGE && sampler.glWrapT() == GL_CLAMP_TO_EDGE
                && sampler.glCompareMode() == (compare ? GL_COMPARE_REF_TO_TEXTURE : 0)
                && (!compare || sampler.glCompareFunction() == GL_LEQUAL), "Observed shadow sampler differs from the supported filter and comparison contract");
    }

    private static void sampledTypes(List<BoundSampler> bindings, Set<Integer> expected, boolean compare) {
        var actual = new java.util.HashSet<Integer>();
        for (var binding : bindings) {
            sampler(binding.parameters(), compare);
            actual.add(binding.uniformType());
        }
        require(actual.equals(expected), "Active composite shadow sampler types differ from the selected pack contract");
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalArgumentException(reason);
    }

    private record Reference(String status, String packName, String originalSettingsSha256, boolean controlsLocked, List<Sample> samples) {}
    private record Sample(String scenario, String backend, boolean referenceZeroToOneDepth, Policy shadowPolicy, Targets shadowTargets,
                          Map<Integer, List<Float>> shadowColorClearValues, Map<String, List<BoundSampler>> compositeShadowSamplers) {}
    private record Policy(int resolution) {}
    private record Targets(boolean allocated, int resolution, Texture allDepth, Texture opaqueDepth, int allDepthMipLevels,
                           int opaqueDepthMipLevels, Sampler allDepthSampler, Sampler opaqueDepthSampler, List<Color> colors) {}
    private record Color(int index, String declaredFormat, boolean flipped, boolean clearedEachFrame,
                         Texture main, Texture alternate, Sampler mainSampler, Sampler alternateSampler) {}
    private record Texture(int width, int height, int glInternalFormat, int glLevel1Width) {}
    private record Sampler(int glMinFilter, int glMagFilter, int glWrapS, int glWrapT, int glCompareMode, int glCompareFunction) {}
    private record BoundSampler(int uniformType, Sampler parameters) {}
}
