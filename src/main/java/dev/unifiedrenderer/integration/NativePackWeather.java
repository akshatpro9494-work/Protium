package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Textures;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.SpirvReflection;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.mixin.WeatherGeometryAccess;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.integration.scene.TerrainDrawUniforms;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Group;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.*;

/** Draws Minecraft's rain and snow columns: into the pack's weather data, or blended over the scene when its rain is plain. */
final class NativePackWeather implements AutoCloseable, Destroyable {
    static final int STRIDE = 64;
    private static final Identifier RAIN = Identifier.withDefaultNamespace("textures/environment/rain.png");
    private static final Identifier SNOW = Identifier.withDefaultNamespace("textures/environment/snow.png");
    private final com.mojang.renderpearl.backend.vulkan.VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final EarlyPipelines<String> pipelines;
    private boolean noted;
    private final PackTerrainSceneProgram.Compiled program;
    private final NativeGraphicsBindings.Plan bindings;
    private final FrameObserver observer;
    private final int renderStage;
    private final NativeOverworldTargets targets;
    private final NativePackInputs.Bound shared;
    private final java.util.List<VulkanGpuTextureView> attachments;
    private boolean closed;
    private boolean retired;

    NativePackWeather(PackTerrainSceneProgram.Compiled program, NativeOverworldTargets targets, NativePackInputs inputs,
                      NativeGraphicsBindings.Limits limits, FrameObserver observer) {
        this.program = program;
        this.targets = targets;
        this.observer = observer;
        renderStage = Integer.parseInt(SceneInputSession.current().orElseThrow().environmentMacros().get("MC_RENDER_STAGE_RAIN_SNOW"));
        bindings = NativeGraphicsBindings.compile(program.contract(), program.vertex().usage(), program.fragment().usage(),
                limits, UniformLayout.OPTIMIZED_SUBSET);
        NativeGraphicsBindings.validateColorAttachmentCount(bindings, program.targets().size());
        var stage = targets.stage(OverworldFrameSchedule.WEATHER);
        attachments = targets.attachments(stage, program.targets());
        shared = inputs.bind("weather", stage, Group.GBUFFERS, bindings, program.contract(), java.util.Set.of("tex"),
                program.targets().stream().map(stage::current).toList(), true);
        int width = targets.depthView().getWidth(0), height = targets.depthView().getHeight(0);
        int[] formats = attachments.stream().mapToInt(target -> VulkanConst.toVk(target.texture().getFormat())).toArray();
        pipelines = new EarlyPipelines<>(backend.vkDevice(), key -> bindings, (key, graphics, layout) ->
                GraphicsPipelines.createSceneRasterPipeline(backend.vkDevice(), graphics, program, layout, STRIDE, attributes(),
                        width, height, formats, false, VK_CULL_MODE_NONE, program.blended()));
        pipelines.prepare(java.util.List.of(OverworldFrameSchedule.WEATHER));
    }

    /** Whether the first draw would not wait for the driver. */
    boolean ready() { return pipelines.settled(); }

    Map<String, Object> record(FrameMemory memory, LevelRenderer renderer, MinecraftFrameInputs.Snapshot frame, Map<String, UniformBlockWriter.Value> live) throws IOException {
        var level = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState;
        var weather = level.weatherRenderState;
        int rain = weather.rainColumns.size(), snow = weather.snowColumns.size();
        if (rain + snow == 0) return Map.of("status", "NOT RUN", "reason", "No live precipitation columns");

        var geometry = (WeatherGeometryAccess) renderer.weatherEffectRenderer();
        byte[] vertices;
        try (var arena = ByteBufferBuilder.exactlySized((rain + snow) * 4 * DefaultVertexFormat.PARTICLE.getVertexSize())) {
            var builder = new BufferBuilder(arena, PrimitiveTopology.QUADS, DefaultVertexFormat.PARTICLE);
            geometry.unifiedRenderer$prepareWeather(builder, weather.rainColumns, level.cameraRenderState.pos,
                    1.0f, weather.radius, weather.intensity);
            geometry.unifiedRenderer$prepareWeather(builder, weather.snowColumns, level.cameraRenderState.pos,
                    0.8f, weather.radius, weather.intensity);
            try (var mesh = builder.buildOrThrow()) {
                vertices = geometry(mesh.vertexBuffer());
            }
        }
        var view = new Matrix4f().set(frame.viewRotation());
        var projection = NativePackSky.gbuffersProjection(frame.projection(), frame.zeroToOneDepth());
        byte[] encoded = LiveFrameUniforms.encode(bindings.requiredUniforms(), "weather", name -> switch (name) {
            case "urTranslator_modelViewProjection" -> matrix(new Matrix4f(projection).mul(view));
            case "urTranslator_modelView" -> matrix(view);
            case "urTranslator_projection" -> matrix(projection);
            case "urTranslator_textureMatrix0" -> matrix(new Matrix4f());
            case "urTranslator_textureMatrix1" -> UniformBlockWriter.floats(TerrainDrawUniforms.lightmapMatrix());
            case "urTranslator_viewportHeight" -> UniformBlockWriter.floats(targets.depthView().getHeight(0));
            case "renderStage" -> UniformBlockWriter.ints(renderStage);
            case LegacyShaderTranslator.SHADOW_ALPHA_REFERENCE -> UniformBlockWriter.floats(0.0001f);
            default -> null;
        }, live);
        var draws = new ArrayList<Map<String, Object>>();
        var vertex = memory.geometry("weather vertices", vertices, observer.enabled());
        var index = memory.geometry(NativePackShadowRaster.quadIndices(vertices.length, false, STRIDE));
        var uniforms = memory.uniform(encoded);
        targets.captureOpaqueVertexBuffer(vertex.buffer(), "weather-vertices");
        String vertexId = Long.toUnsignedString(vertex.handle(), 16);
        if (rain > 0) draws.add(draw(memory, RAIN, 0, rain, vertex, index, uniforms));
        if (snow > 0) draws.add(draw(memory, SNOW, rain * 6, snow, vertex, index, uniforms));
        targets.capture("weather-after", targets.stage(OverworldFrameSchedule.WEATHER), program.targets());
        return Map.ofEntries(Map.entry("status", "LIVE"), Map.entry("draws", draws), Map.entry("rainColumns", rain),
                Map.entry("snowColumns", snow), Map.entry("intensity", weather.intensity), Map.entry("renderStage", renderStage),
                Map.entry("sourceVertexSha256", observer.hash(vertices)), Map.entry("vertexBuffer", vertexId),
                Map.entry("targets", program.targets()), Map.entry("blend", program.blended()),
                Map.entry("depthWrite", false), Map.entry("depthFunction", "GREATER_OR_EQUAL"), Map.entry("cull", "NONE"));
    }

    private Map<String, Object> draw(FrameMemory memory, Identifier name, int first, int columns, FrameMemory.Slice vertex,
                                     FrameMemory.Slice index, FrameMemory.Slice ubo) throws IOException {
        var texture = Minecraft.getInstance().getTextureManager().getTexture(name);
        var view = (VulkanGpuTextureView) Textures.view(texture);
        var sampler = (VulkanGpuSampler) Textures.sampler(texture);
        var image = new NativeGraphicsDescriptors.ImageResource(backend.vkDevice(), view.vkImageView(), sampler.vkSampler(),
                VK_IMAGE_LAYOUT_GENERAL, new NativeGraphicsBindings.ImageMetadata(NativeGraphicsBindings.Dimension.D2,
                NativeGraphicsBindings.Scalar.FLOAT, "rgba8", false, false, view.getWidth(0), view.getHeight(0), 1, view.mipLevels(), 1), view);
        var resources = new LinkedHashMap<>(shared.resources());
        resources.put(bindings.requiredUniforms().name(), ubo.uniform());
        resources.put("tex", image);
        MaterialTextures.bind(resources, bindings.descriptors(), view);
        var descriptors = memory.descriptors(bindings, resources);
        var graphics = pipelines.get(OverworldFrameSchedule.WEATHER);
        if (!noted) {
            noted = true;
            observer.module("weather.vert", program.vertex().module().spirv());
            observer.module("weather.frag", program.fragment().module().spirv());
        }
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            shared.copy(commands, stack);
            GraphicsPipelines.recordIndexedScene(commands, stack, graphics, descriptors, vertex, index,
                    first, columns * 6, attachments, targets.depthView());
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not end weather draw");
            encoder.execute(commands);
        }
        return Map.of("texture", name.toString(), "firstIndex", first, "indices", columns * 6,
                "view", Long.toHexString(image.view()), "sampler", Long.toHexString(image.sampler()));
    }

    private List<GraphicsPipelines.Attribute> attributes() {
        return particleAttributes(program.vertex());
    }

    static List<GraphicsPipelines.Attribute> particleAttributes(PackPrepareProgram.Stage vertex) {
        var offsets = Map.of("urTranslator_vertex", 0, "urTranslator_texCoord0", 16,
                "urTranslator_color", 32, "urTranslator_texCoord1", 48);
        return vertex.usage().active().stream().map(input -> input.declaration())
                .filter(input -> input.kind() == SpirvReflection.Kind.INPUT)
                .map(input -> new GraphicsPipelines.Attribute(input.location(), VK_FORMAT_R32G32B32A32_SFLOAT,
                        java.util.Objects.requireNonNull(offsets.get(input.name()), "Unknown weather input " + input.name()))).toList();
    }

    static byte[] geometry(ByteBuffer source) {
        int size = DefaultVertexFormat.PARTICLE.getVertexSize();
        if (size != 28 || source.remaining() == 0 || source.remaining() % (size * 4) != 0)
            throw new IllegalArgumentException("Invalid game weather vertex extent");
        var input = source.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        var output = ByteBuffer.allocate(input.remaining() / size * STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        for (int p = input.position(); p < input.limit(); p += size) {
            output.putFloat(input.getFloat(p)).putFloat(input.getFloat(p + 4)).putFloat(input.getFloat(p + 8)).putFloat(1);
            output.putFloat(input.getFloat(p + 12)).putFloat(input.getFloat(p + 16)).putFloat(0).putFloat(1);
            for (int i = 20; i < 24; i++) output.putFloat(Byte.toUnsignedInt(input.get(p + i)) / 255f);
            output.putFloat(input.getShort(p + 24)).putFloat(input.getShort(p + 26)).putFloat(0).putFloat(1);
        }
        return output.array();
    }

    private static UniformBlockWriter.Value matrix(Matrix4f value) {
        return UniformBlockWriter.floats(value.get(new float[16]));
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        encoder.queueForDestroy(this);
    }

    boolean retired() { return retired; }

    @Override public void destroy() {
        pipelines.destroy();
        retired = true;
    }
}
