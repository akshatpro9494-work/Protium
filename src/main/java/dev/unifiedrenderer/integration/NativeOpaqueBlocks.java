package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Pipelines;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.scene.FeatureRoutes;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.integration.scene.RouteCounters;
import dev.unifiedrenderer.integration.scene.TerrainDrawUniforms;
import dev.unifiedrenderer.shader.runtime.FeatureProgram;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import org.lwjgl.vulkan.VK10;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** The passes that draw the submitted world features: with the solid terrain, before the water and through everything. */
final class NativeOpaqueBlocks implements AutoCloseable {
    private final NativeFeatureDraws features;
    private final FrameObserver observer;
    private final java.util.Set<Long> capturedTextures = new java.util.HashSet<>();
    private final Map<String, Integer> capturedLabels = new java.util.HashMap<>();
    private boolean witnessedBolt, witnessedDecal;
    private int ordinal;

    NativeOpaqueBlocks(Map<FeatureProgram, PackTerrainSceneProgram.Compiled> programs, NativeOverworldTargets targets, NativePackInputs inputs,
                       NativeGraphicsBindings.Limits limits, FrameObserver observer) {
        this.observer = observer;
        features = new NativeFeatureDraws(programs, targets, inputs, limits, observer);
    }

    /** The executor, which the hand shares. */
    NativeFeatureDraws features() { return features; }

    private static NativeFeatureDraws.Pass pass(FrameMemory memory, NativeOverworldTargets frame, OverworldFrameSchedule.Stage stage,
                                                MinecraftFrameInputs.Snapshot snapshot, Map<String, UniformBlockWriter.Value> live) {
        var values = new LinkedHashMap<>(live);
        values.put("urTranslator_viewportHeight", UniformBlockWriter.floats(frame.depthView().getHeight(0)));
        values.put("urTranslator_textureMatrix1", UniformBlockWriter.floats(TerrainDrawUniforms.lightmapMatrix()));
        return new NativeFeatureDraws.Pass(memory, stage, NativePackSky.gbuffersProjection(snapshot.projection(), snapshot.zeroToOneDepth()),
                MinecraftFrameInputs.shake(snapshot), values);
    }

    Map<String, Object> record(FrameMemory memory, NativeOverworldTargets frame, MinecraftFrameInputs.Snapshot snapshot,
                               Map<String, UniformBlockWriter.Value> live) throws IOException {
        features.releaseClosedPages();
        var pass = pass(memory, frame, frame.stage(OverworldFrameSchedule.MODELS), snapshot, live);
        var sources = GameFeatureInputs.draws(snapshot, GameFeatureInputs.Phase.SOLID);
        if (observer.enabled()) return recordObserved(pass, frame, sources);
        features.drawAll(pass, sources, false);
        return Map.of();
    }

    /** As {@link #record}, with the boundaries, groups and receipts a capture keeps. */
    private Map<String, Object> recordObserved(NativeFeatureDraws.Pass pass, NativeOverworldTargets frame,
                                               List<GameFeatureInputs.FeatureDraw> sources) throws IOException {
        // Captures follow the targets of the block program.
        var targets = features.program(FeatureProgram.BLOCK).targets();
        boolean entities = features.program(FeatureProgram.ENTITIES) != null, extraModels = Boolean.getBoolean("unifiedrenderer.fixtureExtraModels");
        var draws = new ArrayList<Map<String, Object>>();
        var groups = new ArrayList<Map<String, Object>>();
        for (int first = 0; first < sources.size();) {
            var source = sources.get(first);
            String name = name(source);
            int end = first + 1;
            while (end < sources.size() && name(sources.get(end)).equals(name)
                    && Objects.equals(sources.get(end).texture("Sampler0"), source.texture("Sampler0"))) end++;
            boolean decal = Pipelines.of(source.type()) == Pipelines.CRUMBLING;
            boolean extraDecal = decal && !witnessedDecal && ordinal != 0 && ordinal != 7;
            if (decal) witnessedDecal = true;
            if (extraDecal) frame.capture("crumbling-before", pass.stage(), List.of(0));
            for (int index = first; index < end; index++) {
                var draw = sources.get(index);
                boolean verify = (ordinal == 0 || ordinal == 7 || extraDecal) && (draw.entity() || special(draw) || extraModels);
                draws.add(receipt(pass, frame, draw, "opaque-entity-vertices-" + index, verify));
            }
            if (extraDecal) frame.capture("crumbling-after", pass.stage(), List.of(0));
            if (entities) frame.capture("opaque-group-" + groups.size(), pass.stage(), ordinal == 0 || ordinal == 7 ? targets : List.of());
            groups.add(Map.of("firstDraw", first, "drawCount", end - first, "kind", decal ? "BLOCK_DAMAGE" : source.entity() ? "ENTITY" : "BLOCK_ENTITY"));
            first = end;
        }
        if (draws.isEmpty() && Boolean.getBoolean("unifiedrenderer.fixtureOpaqueChests"))
            throw new IllegalStateException("The isolated opaque witness did not submit a live chest mesh");
        frame.capture("opaque-blocks-after", pass.stage(), targets);
        ordinal++;
        return Map.of("draws", draws, "groups", groups);
    }

    /**
     * @param phase {@code TRANSLUCENT} right after deferred1; {@code AFTER_TERRAIN} after the water and late particles;
     *              {@code SEE_THROUGH}, which Iris draws after the world border in the translucent phase (iris-det-x2)
     */
    Map<String, Object> recordTranslucent(FrameMemory memory, NativeOverworldTargets frame, MinecraftFrameInputs.Snapshot snapshot,
                                          Map<String, UniformBlockWriter.Value> live, GameFeatureInputs.Phase phase) throws IOException {
        var sources = GameFeatureInputs.draws(snapshot, phase);
        if (sources.isEmpty()) return Map.of("status", "NOT RUN", "draws", List.of());
        String prefix = switch (phase) {
            case SEE_THROUGH -> "see-through-text-";
            case AFTER_TERRAIN -> "after-terrain-";
            default -> "special-translucent-";
        };
        var pass = pass(memory, frame, frame.stage(switch (phase) {
            case SEE_THROUGH -> OverworldFrameSchedule.SEE_THROUGH;
            case AFTER_TERRAIN -> OverworldFrameSchedule.AFTER_TERRAIN;
            default -> OverworldFrameSchedule.TRANSLUCENT_MODELS;
        }), snapshot, live);
        var draws = new ArrayList<Map<String, Object>>();
        if (!observer.enabled()) features.drawAll(pass, sources, false);
        else for (var source : sources) {
            var program = features.program(source.route().program());
            int index = draws.size();
            boolean bolt = Pipelines.of(source.type()) == Pipelines.LIGHTNING;
            boolean evidenceFrame = ordinal == 1 || ordinal == 8 || bolt && !witnessedBolt;
            if (bolt) witnessedBolt = true;
            if (evidenceFrame) frame.capture(prefix + index + "-before", pass.stage(), program.targets());
            draws.add(receipt(pass, frame, source, prefix + "vertices-" + index, evidenceFrame));
            if (evidenceFrame) frame.capture(prefix + index + "-after", pass.stage(), program.targets());
            // Every late depth writer (the bolt, translucent entity features) keeps its depth for the water chain.
            else if (pipeline(source).state.depthWrite()) frame.captureHistory(frame.depth(), 0, prefix + index + "-after-depth");
        }
        features.flush();
        return Map.of("status", "LIVE", "draws", draws);
    }

    private NativeFeatureDraws.Pipeline pipeline(GameFeatureInputs.FeatureDraw source) {
        return features.pipeline(Pipelines.of(source.type()), features.program(source.route().program()));
    }

    private String name(GameFeatureInputs.FeatureDraw source) { return pipeline(source).name; }

    /** Anything but the ordinary solid models. */
    private static boolean special(GameFeatureInputs.FeatureDraw source) {
        return switch (source.route().program()) {
            case BLOCK, ENTITIES, ENTITIES_GLINT -> false;
            default -> true;
        };
    }

    /** Draws and describes one submission for a capture. */
    private Map<String, Object> receipt(NativeFeatureDraws.Pass pass, NativeOverworldTargets frame, GameFeatureInputs.FeatureDraw source,
                                        String vertexEvidence, boolean verifyVertices) throws IOException {
        var drawn = features.draw(pass, source, features.program(source.route().program()), verifyVertices ? vertexEvidence : null);
        var pipeline = drawn.pipeline();
        var state = pipeline.state;
        var resources = drawn.resources();
        captureTexture(frame, resources, "tex", special(source) ? pipeline.name + "-texture"
                : pipeline.name.equals("opaque-block") ? "opaque-blocks-atlas" : vertexEvidence.replace("-vertices-", "-texture-"));
        captureTexture(frame, resources, "urEntityOverlay", "opaque-entity-overlay");
        captureTexture(frame, resources, "glintTexture", "opaque-armor-glint-texture");
        if (verifyVertices) frame.captureOpaqueVertexBuffer(drawn.vertex().buffer(), vertexEvidence);
        var textures = new LinkedHashMap<String, Object>();
        for (var binding : drawn.program().bindings().descriptors()) {
            if (!(resources.get(binding.name()) instanceof NativeGraphicsDescriptors.ImageResource image)) continue;
            String name = binding.name();
            String id = switch (image.lifetimeAnchor()) {
                case VulkanGpuTextureView view -> NativeOverworldFullscreen.id((VulkanGpuTexture) view.texture());
                case NativeStorageImages.Image owned -> Long.toUnsignedString(owned.imageHandle(), 16);
                default -> throw new IllegalStateException("Unknown feature image owner for " + name);
            };
            String label = image.lifetimeAnchor() instanceof VulkanGpuTextureView view ? view.texture().getLabel() : name;
            textures.put(name, Map.of("binding", binding.binding(), "image", id, "view", Long.toUnsignedString(image.view(), 16),
                    "sampler", Long.toUnsignedString(image.sampler(), 16), "layout", "GENERAL",
                    "label", label == null ? "" : label,
                    "extent", List.of(image.metadata().width(), image.metadata().height(), image.metadata().depth())));
        }
        var program = drawn.program().compiled();
        var type = Pipelines.of(source.type());
        return Map.ofEntries(Map.entry("material", source.owner()), Map.entry("indexCount", drawn.indexCount()),
                Map.entry("pipeline", type.getLocation().toString()), Map.entry("shaderVariant", pipeline.name),
                Map.entry("item", source.item() == null ? Map.of() : source.item()),
                Map.entry("vertexCount", drawn.vertexCount()), Map.entry("vertexSha256", PackPrepareProgram.hash(drawn.vertices())),
                Map.entry("uniformSha256", PackPrepareProgram.hash(drawn.uniformBytes())), Map.entry("uniforms", drawn.uniforms()),
                Map.entry("resources", textures), Map.entry("program", program.vertex().resource()),
                Map.entry("drawTargets", program.targets()),
                Map.entry("depthOp", state.depthOp() == VK10.VK_COMPARE_OP_ALWAYS ? "ALWAYS" : state.depthOp() == VK10.VK_COMPARE_OP_EQUAL ? "EQUAL" : "GREATER_OR_EQUAL"),
                Map.entry("sceneMode", type == Pipelines.CRUMBLING ? "DAMAGE" : type == Pipelines.LIGHTNING ? "LIGHTNING" : "STANDARD"),
                Map.entry("polygonOffset", state.biased() ? List.of((int) state.biasSlope(), (int) state.biasConstant()) : List.of()),
                Map.entry("depthWrite", state.depthWrite()),
                Map.entry("blendSlots", state.blended() ? state.blend().stream().map(Objects::nonNull).toList() : List.of()),
                Map.entry("vertexBuffer", Long.toUnsignedString(drawn.vertex().handle(), 16)),
                Map.entry("preparedGroup", source.preparedGroup()), Map.entry("sourceVertexOffset", source.stageVertexOffset()),
                Map.entry("cull", state.cull() == VK10.VK_CULL_MODE_NONE ? "NONE" : "BACK"), Map.entry("blend", state.blended()));
    }

    private void captureTexture(NativeOverworldTargets frame, Map<String, NativeGraphicsDescriptors.Resource> resources, String name, String label) {
        if (!(resources.get(name) instanceof NativeGraphicsDescriptors.ImageResource resource)) return;
        var image = (VulkanGpuTexture) ((VulkanGpuTextureView) resource.lifetimeAnchor()).texture();
        if ((image.usage() & GpuTexture.USAGE_COPY_SRC) == 0 || !capturedTextures.add(image.vkImage())) return;
        // Draws of one pipeline can use several textures, such as the pages of a font.
        int before = capturedLabels.merge(label, 1, Integer::sum) - 1;
        frame.captureHistory(image, 0, before == 0 ? label : label + "-" + before);
    }

    @Override public void close() { features.close(); }

    boolean retired() { return features.retired(); }
}
