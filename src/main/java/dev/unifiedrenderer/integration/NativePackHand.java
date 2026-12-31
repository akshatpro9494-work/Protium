package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Pipelines;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.integration.scene.RouteCounters;
import dev.unifiedrenderer.integration.scene.TerrainDrawUniforms;
import dev.unifiedrenderer.shader.runtime.FeatureProgram;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import net.minecraft.client.Minecraft;
import org.joml.Matrix4f;
import org.lwjgl.vulkan.VK10;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The first-person hands. As in Iris a hand is drawn whole in one of two passes: with {@code gbuffers_hand} between the
 * opaque features and the copy of the opaque depth (iris-hand-r5, iris-empty-hand-r1), or, when it holds a translucent
 * block, with {@code gbuffers_hand_water} at the end of the translucent phase (iris-det-x2). Both have their own projection.
 */
final class NativePackHand implements AutoCloseable {
    private final NativeFeatureDraws features;
    private final GameHandModels models = new GameHandModels(Minecraft.getInstance());
    private final FrameObserver observer;
    private List<GameFeatureInputs.FeatureDraw> pendingWater = List.of();
    private Matrix4f pendingProjection;
    private int ordinal;
    private boolean closed;

    NativePackHand(NativeFeatureDraws features, FrameObserver observer) {
        this.features = features;
        this.observer = observer;
    }

    Map<String, Object> record(FrameMemory memory, NativeOverworldTargets frame, MinecraftFrameInputs.Snapshot snapshot, Map<String, UniformBlockWriter.Value> live) throws IOException {
        var capture = models.capture(snapshot);
        var stage = frame.stage(OverworldFrameSchedule.HAND);
        var solidDraws = capture.draws().stream().filter(draw -> !capture.translucent(draw)).toList();
        pendingWater = features.program(FeatureProgram.HAND_WATER) == null ? List.of() : capture.draws().stream().filter(capture::translucent).toList();
        pendingProjection = capture.projection() == null ? null
                : NativePackSky.gbuffersProjection(capture.projection().get(new float[16]), snapshot.zeroToOneDepth());
        String status = !"LIVE".equals(capture.status()) || !solidDraws.isEmpty() ? capture.status() : "EMPTY";
        var receipt = new LinkedHashMap<String, Object>();
        receipt.put("status", status);
        receipt.put("reason", "EMPTY".equals(status) ? "No solid hand geometry" : capture.reason());
        receipt.put("mainHand", capture.mainHand());
        receipt.put("offHand", capture.offHand());
        if (Boolean.getBoolean("unifiedrenderer.fixtureHeldItem") && !"LIVE".equals(status)
                && net.minecraft.client.Minecraft.getInstance().options.getCameraType().isFirstPerson())
            throw new IllegalStateException("The held-item witness did not stage a live solid hand: " + capture.reason());
        if (!"LIVE".equals(status)) {
            ordinal++;
            return receipt;
        }
        var targets = features.program(FeatureProgram.HAND).targets();
        if (ordinal == 0 || ordinal == 7) frame.capture("hand-before", stage, targets);
        var draws = draw(memory, frame, live, stage, solidDraws, false);
        frame.capture("hand-after", stage, targets);
        ordinal++;
        receipt.put("handProjection", floats(capture.projection()));
        receipt.put("draws", draws);
        return receipt;
    }

    /** The hands captured with this frame's solid ones that hold a translucent block. */
    Map<String, Object> recordTranslucent(FrameMemory memory, NativeOverworldTargets frame, Map<String, UniformBlockWriter.Value> live) throws IOException {
        var pending = pendingWater;
        pendingWater = List.of();
        if (pending.isEmpty()) return Map.of("status", "EMPTY", "reason", "No translucent hand geometry");
        var stage = frame.stage(OverworldFrameSchedule.HAND_WATER);
        var draws = draw(memory, frame, live, stage, pending, true);
        frame.capture("hand_water-after", stage, features.program(FeatureProgram.HAND_WATER).targets());
        return Map.of("status", "LIVE", "draws", draws);
    }

    private List<Map<String, Object>> draw(FrameMemory memory, NativeOverworldTargets frame, Map<String, UniformBlockWriter.Value> live, OverworldFrameSchedule.Stage stage,
                                           List<GameFeatureInputs.FeatureDraw> sources, boolean translucent) throws IOException {
        var values = new LinkedHashMap<>(live);
        values.put("urTranslator_viewportHeight", UniformBlockWriter.floats(frame.depthView().getHeight(0)));
        values.put("urTranslator_textureMatrix1", UniformBlockWriter.floats(TerrainDrawUniforms.lightmapMatrix()));
        var pass = new NativeFeatureDraws.Pass(memory, stage, pendingProjection, null, values);
        var draws = new ArrayList<Map<String, Object>>();
        if (!frame.observer.enabled()) features.drawAll(pass, sources, translucent);
        else for (var source : sources) draws.add(receipt(source, features.draw(pass, source, features.program(source.route().program(translucent)), null)));
        features.flush();
        return draws;
    }

    private static Map<String, Object> receipt(GameFeatureInputs.FeatureDraw source, NativeFeatureDraws.Drawn drawn) {
        var state = drawn.pipeline().state;
        var bound = new LinkedHashMap<String, Object>();
        for (var binding : drawn.program().bindings().descriptors()) bound.put(binding.name(), binding.binding());
        return Map.ofEntries(Map.entry("material", source.owner()),
                Map.entry("renderedItem", source.item() == null ? "none (bare arm)" : source.item()),
                Map.entry("indexCount", drawn.indexCount()), Map.entry("vertexCount", drawn.vertexCount()),
                Map.entry("vertexSha256", PackPrepareProgram.hash(drawn.vertices())),
                Map.entry("uniformSha256", PackPrepareProgram.hash(drawn.uniformBytes())), Map.entry("uniforms", drawn.uniforms()),
                Map.entry("bindings", bound), Map.entry("program", drawn.program().compiled().vertex().resource()),
                Map.entry("pipeline", Pipelines.of(source.type()).getLocation().toString()),
                Map.entry("depthOp", "GREATER_OR_EQUAL"), Map.entry("depthWrite", state.depthWrite()),
                Map.entry("cull", state.cull() == VK10.VK_CULL_MODE_NONE ? "NONE" : "BACK"),
                Map.entry("blend", state.blended() ? "SRC_ALPHA ONE_MINUS_SRC_ALPHA ONE ONE_MINUS_SRC_ALPHA" : false),
                Map.entry("modelView", source.transform().modelView()));
    }

    private static List<Float> floats(Matrix4f matrix) {
        var words = matrix.get(new float[16]);
        var result = new ArrayList<Float>(16);
        for (float word : words) result.add(word);
        return result;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        models.close();
    }

    /** The programs and pipelines belong to the shared executor. */
    boolean retired() { return closed; }
}
