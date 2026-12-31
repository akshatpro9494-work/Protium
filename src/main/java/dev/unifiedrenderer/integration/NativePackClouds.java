package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.WorldState;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.mixin.CloudRendererAccess;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackCloudProgram;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Group;
import net.minecraft.client.CloudStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.util.ARGB;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.*;

/**
 * The game's block clouds, for packs that do not draw clouds of their own. The game keeps their faces in a buffer that it
 * only rebuilds when the camera reaches another cloud cell; each face is one instance of six vertices.
 */
final class NativePackClouds implements AutoCloseable, Destroyable {
    private static final int FACE_BYTES = 3;
    private static final double CELL = 12;
    private final com.mojang.renderpearl.backend.vulkan.VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    /** One for each way the game can draw them; flat clouds are seen from both sides. */
    private final EarlyPipelines<CloudStatus> pipelines;
    private final PackCloudProgram.Compiled clouds;
    private final NativeGraphicsBindings.Plan bindings;
    private final NativeOverworldTargets targets;
    private final NativePackInputs.Bound shared;
    private final List<VulkanGpuTextureView> attachments;
    private final VulkanGpuTexture white = NativeFeatureDraws.createUntexturedWhite();
    private final VulkanGpuTextureView whiteView = (VulkanGpuTextureView) RenderSystem.getDevice().createTextureView(white);
    private final FrameObserver observer;
    private final int renderStage;
    private boolean closed, retired;

    NativePackClouds(PackCloudProgram.Compiled clouds, NativeOverworldTargets targets, NativePackInputs inputs,
                     NativeGraphicsBindings.Limits limits, FrameObserver observer) {
        this.clouds = clouds;
        this.targets = targets;
        this.observer = observer;
        var program = clouds.program();
        renderStage = Integer.parseInt(SceneInputSession.current().orElseThrow().environmentMacros().get("MC_RENDER_STAGE_CLOUDS"));
        bindings = NativeGraphicsBindings.compile(program.contract(), program.vertex().usage(), program.fragment().usage(),
                limits, UniformLayout.OPTIMIZED_SUBSET);
        NativeGraphicsBindings.validateColorAttachmentCount(bindings, program.targets().size());
        var stage = targets.stage(OverworldFrameSchedule.CLOUDS);
        attachments = targets.attachments(stage, program.targets());
        shared = inputs.bind("clouds", stage, Group.GBUFFERS, bindings, program.contract(), Set.of("tex"),
                program.targets().stream().map(stage::current).toList(), true);
        // One byte each: which cell in x and z, and which side of it.
        var attributes = program.vertex().usage().active().stream().map(input -> input.declaration())
                .filter(input -> input.kind() == dev.unifiedrenderer.compiler.SpirvReflection.Kind.INPUT)
                .map(input -> new GraphicsPipelines.Attribute(input.location(), VK_FORMAT_R8_SINT, PackCloudProgram.FACE.indexOf(input.name()))).toList();
        int width = targets.depthView().getWidth(0), height = targets.depthView().getHeight(0);
        int[] formats = attachments.stream().mapToInt(view -> VulkanConst.toVk(view.texture().getFormat())).toArray();
        pipelines = new EarlyPipelines<>(backend.vkDevice(), key -> bindings, (key, graphics, layout) ->
                GraphicsPipelines.createSceneRasterPipeline(backend.vkDevice(), graphics, program, layout, FACE_BYTES, attributes, width, height, formats,
                        true, key == CloudStatus.FAST ? VK_CULL_MODE_NONE : VK_CULL_MODE_BACK_BIT, program.blended(), GraphicsPipelines.SceneMode.INSTANCED));
        var status = status(Minecraft.getInstance().options.getCloudStatus());
        if (status != CloudStatus.OFF) pipelines.prepare(List.of(status));
    }

    /** Whether the first draw would not wait for the driver. */
    boolean ready() { return pipelines.settled(); }

    private CloudStatus status(CloudStatus game) {
        return switch (clouds.style()) {
            case FAST -> CloudStatus.FAST;
            case FANCY -> CloudStatus.FANCY;
            case GAME -> game;
        };
    }

    Map<String, Object> record(FrameMemory memory, LevelRenderer renderer, MinecraftFrameInputs.Snapshot frame, Map<String, UniformBlockWriter.Value> live) {
        var state = Minecraft.getInstance().gameRenderer.gameRenderState();
        var level = state.levelRenderState;
        var options = state.optionsRenderState;
        var status = status(options.cloudStatus);
        if (status == CloudStatus.OFF || ARGB.alpha(level.cloudColor) == 0) return Map.of("status", "NOT RUN", "reason", "No clouds");
        var game = renderer.cloudRenderer();
        var eye = level.cameraRenderState.pos;
        // The game prepares its clouds later in the frame; doing it twice changes nothing.
        WorldState.prepareClouds(game, level, status, options.cloudRange, eye);
        var access = (CloudRendererAccess) game;
        int faces = access.unifiedRenderer$faceCount();
        if (access.unifiedRenderer$cells() == null || faces == 0) return Map.of("status", "NOT RUN", "reason", "No cloud in range");

        // As in CloudRenderer.prepare: the texture drifts by one cell in 400 ticks and repeats.
        var cells = access.unifiedRenderer$cells();
        float drift = (level.gameTime % (cells.width() * 400L) + WorldState.partial(level)) * 0.030000001f;
        float x = -inCell(eye.x + drift, cells.width()), z = -inCell(eye.z + (double) 3.96f, cells.height());
        float y = (float) (level.cloudHeight - eye.y);
        var view = new Matrix4f().set(frame.viewRotation()).translate(x, y, z);
        var projection = NativePackSky.gbuffersProjection(frame.projection(), frame.zeroToOneDepth());
        byte[] encoded = LiveFrameUniforms.encode(bindings.requiredUniforms(), "clouds", name -> switch (name) {
            case "urTranslator_modelViewProjection" -> matrix(new Matrix4f(projection).mul(view));
            case "urTranslator_modelView" -> matrix(view);
            case "urTranslator_projection" -> matrix(projection);
            case "urTranslator_textureMatrix0", "urTranslator_textureMatrix1" -> matrix(new Matrix4f());
            case "urTranslator_viewportHeight" -> UniformBlockWriter.floats(targets.depthView().getHeight(0));
            case "renderStage" -> UniformBlockWriter.ints(renderStage);
            case LegacyShaderTranslator.SHADOW_ALPHA_REFERENCE -> UniformBlockWriter.floats(clouds.alphaReference());
            case PackCloudProgram.COLOR -> {
                var color = ARGB.vector4fFromARGB32(level.cloudColor);
                yield UniformBlockWriter.floats(color.x, color.y, color.z, color.w);
            }
            default -> null;
        }, live);
        var resources = new LinkedHashMap<>(shared.resources());
        resources.put(bindings.requiredUniforms().name(), memory.uniform(encoded).uniform());
        resources.put("tex", NativeFeatureDraws.untexturedWhite(backend.vkDevice(), whiteView));
        MaterialTextures.bind(resources, bindings.descriptors(), null);
        var descriptors = memory.descriptors(bindings, resources);
        var graphics = pipelines.get(status);
        var buffer = ((VulkanGpuBuffer) access.unifiedRenderer$faces().currentBuffer()).vkBuffer();
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            shared.copy(commands, stack);
            GraphicsPipelines.recordInstancedScene(commands, stack, graphics, descriptors, buffer, 6, faces, attachments, targets.depthView());
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not record the clouds");
            encoder.execute(commands);
        }
        targets.capture("clouds-after", targets.stage(OverworldFrameSchedule.CLOUDS), clouds.program().targets());
        return Map.of("status", "LIVE", "faces", faces, "cloudStatus", status.name(), "offset", List.of(x, y, z),
                "targets", clouds.program().targets(), "blend", clouds.program().blended());
    }

    private static float inCell(double position, int cells) {
        double size = cells * CELL, inTexture = position - Math.floor(position / size) * size;
        return (float) (inTexture - Math.floor(inTexture / CELL) * CELL);
    }

    private static UniformBlockWriter.Value matrix(Matrix4f value) { return UniformBlockWriter.floats(value.get(new float[16])); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        whiteView.close();
        white.close();
        encoder.queueForDestroy(this);
    }

    boolean retired() { return retired; }

    @Override public void destroy() {
        pipelines.destroy();
        retired = true;
    }
}
