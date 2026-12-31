package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Textures;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.renderpearl.api.textures.AddressMode;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.scene.RouteCounters;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.integration.scene.TerrainDrawUniforms;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Group;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import net.minecraft.client.Minecraft;
import net.minecraft.client.particle.SingleQuadParticle;
import net.minecraft.client.renderer.state.level.QuadParticleRenderState;
import org.joml.Matrix4f;
import org.joml.Matrix3f;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.*;

/** Records witnessed particle atlas routes with live game geometry. */
final class NativePackParticles implements AutoCloseable, Destroyable {
    enum Route {
        OPAQUE("particles", SingleQuadParticle.Layer.OPAQUE),
        ITEMS("particles_items", SingleQuadParticle.Layer.OPAQUE_ITEMS),
        TRANSLUCENT_ITEMS("particles_translucent_items", SingleQuadParticle.Layer.TRANSLUCENT_ITEMS),
        TERRAIN("particles_terrain", SingleQuadParticle.Layer.OPAQUE_TERRAIN),
        TRANSLUCENT_TERRAIN("particles_translucent_terrain", SingleQuadParticle.Layer.TRANSLUCENT_TERRAIN),
        TRANSLUCENT("particles_translucent", SingleQuadParticle.Layer.TRANSLUCENT),
        /** Iris draws the world border with gbuffers_textured (the particle program) after the weather (iris-det-x2). */
        WORLD_BORDER("world_border", null);

        boolean blended() { return layer == null || layer.translucent(); }

        /** Whether the native renderer draws the batch; the features exist to leave one out in a comparison. */
        boolean enabled() {
            return switch (this) {
                case OPAQUE, WORLD_BORDER -> true;
                case ITEMS, TRANSLUCENT_ITEMS -> RenderMode.feature("unifiedrenderer.persistentOverworldItemParticles");
                case TERRAIN -> RenderMode.feature("unifiedrenderer.persistentOverworldTerrainParticles");
                case TRANSLUCENT_TERRAIN -> RenderMode.feature("unifiedrenderer.persistentOverworldGlassParticles");
                case TRANSLUCENT -> RenderMode.feature("unifiedrenderer.persistentOverworldTranslucentParticles");
            };
        }

        static Route forStage(String name) {
            for (var route : values()) if (route.stage.equals(name)) return route;
            throw new IllegalArgumentException("Unknown particle stage " + name);
        }

        final String stage;
        final SingleQuadParticle.Layer layer;

        Route(String stage, SingleQuadParticle.Layer layer) {
            this.stage = stage;
            this.layer = layer;
        }

        /** The route that draws a layer: its own, or for a layer of another mod the one with the same texture and blending. Null for a texture of its own. */
        static Route of(SingleQuadParticle.Layer layer) {
            Route like = null;
            for (var route : ROUTES) {
                if (route.layer == null) continue;
                if (layer.equals(route.layer)) return route;
                if (layer.translucent() == route.layer.translucent() && layer.textureAtlasLocation().equals(route.layer.textureAtlasLocation())) like = route;
            }
            return like;
        }

        private static final Route[] ROUTES = values();
    }
    private final com.mojang.renderpearl.backend.vulkan.VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final EarlyPipelines<Route> pipelines;
    private boolean noted;
    private final PackTerrainSceneProgram.Compiled program;
    private final NativeGraphicsBindings.Plan bindings;
    private final FrameObserver observer;
    private final Route route;
    private final int renderStage;
    private final OverworldFrameSchedule.Stage stage;
    private final NativeOverworldTargets targets;
    private final NativePackInputs.Bound shared;
    private final java.util.List<VulkanGpuTextureView> views;
    private final java.util.List<Boolean> blend;
    private final VulkanGpuSampler atlasSampler;
    private boolean closed;
    private boolean retired;

    NativePackParticles(PackTerrainSceneProgram.Compiled program, NativeOverworldTargets targets, NativePackInputs inputs,
                        NativeGraphicsBindings.Limits limits, FrameObserver observer, Route route) {
        this.program = program;
        this.targets = targets;
        this.observer = observer;
        this.route = route;
        renderStage = Integer.parseInt(SceneInputSession.current().orElseThrow().environmentMacros()
                .get(route == Route.WORLD_BORDER ? "MC_RENDER_STAGE_WORLD_BORDER" : "MC_RENDER_STAGE_PARTICLES"));
        bindings = NativeGraphicsBindings.compile(program.contract(), program.vertex().usage(), program.fragment().usage(),
                limits, UniformLayout.OPTIMIZED_SUBSET);
        NativeGraphicsBindings.validateColorAttachmentCount(bindings, program.targets().size());
        stage = targets.stage(route.stage);
        views = targets.attachments(stage, program.targets());
        blend = route.blended() ? program.blended() : java.util.List.of();
        shared = inputs.bind(route.stage, stage, Group.GBUFFERS, bindings, program.contract(), java.util.Set.of("tex"),
                program.targets().stream().map(stage::current).toList(), true);
        // Iris clamps both the block and item particle atlas views to LOD zero.
        atlasSampler = route != Route.OPAQUE && route != Route.TRANSLUCENT && route != Route.WORLD_BORDER ? (VulkanGpuSampler) RenderSystem.getDevice().createSampler(
                AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST, FilterMode.NEAREST,
                1, java.util.OptionalDouble.of(0)) : null;
        int width = targets.depthView().getWidth(0), height = targets.depthView().getHeight(0);
        int[] formats = views.stream().mapToInt(view -> VulkanConst.toVk(view.texture().getFormat())).toArray();
        boolean border = route == Route.WORLD_BORDER;
        pipelines = new EarlyPipelines<>(backend.vkDevice(), key -> bindings, (key, graphics, layout) ->
                GraphicsPipelines.createSceneRasterPipeline(backend.vkDevice(), graphics, program, layout,
                        NativePackWeather.STRIDE, NativePackWeather.particleAttributes(program.vertex()), width, height, formats,
                        true, border ? VK_CULL_MODE_NONE : VK_CULL_MODE_BACK_BIT, blend,
                        border ? GraphicsPipelines.SceneMode.WORLD_BORDER : GraphicsPipelines.SceneMode.STANDARD));
        pipelines.prepare(java.util.List.of(route));
    }

    /** Whether the first draw would not wait for the driver. */
    boolean ready() { return pipelines.settled(); }

    Map<String, Object> record(FrameMemory memory, MinecraftFrameInputs.Snapshot frame, Map<String, UniformBlockWriter.Value> live) throws IOException {
        var client = Minecraft.getInstance();
        var particleState = client.gameRenderer.gameRenderState().levelRenderState.particlesRenderState;
        byte[] vertices;
        var border = route == Route.WORLD_BORDER ? WorldBorderDraw.of(client, frame) : null;
        if (route == Route.WORLD_BORDER) {
            if (border == null) return Map.of("status", "NOT RUN", "reason", "No visible world border");
            vertices = border.vertices();
        } else try (var arena = new ByteBufferBuilder(4096)) {
            var builder = new BufferBuilder(arena, PrimitiveTopology.QUADS, DefaultVertexFormat.PARTICLE);
            for (var group : particleState.particles) {
                if (group instanceof QuadParticleRenderState quads) {
                    for (var layer : quads.layers()) {
                        var drawing = Route.of(layer);
                        if (drawing == route) quads.buildLayer(layer, builder);
                        else if (drawing == null && route == Route.OPAQUE) RouteCounters.skipped(layer.textureAtlasLocation().toString(), "particles with a texture of their own");
                    }
                }
            }
            var mesh = builder.build();
            if (mesh == null) return Map.of("status", "NOT RUN", "reason", "No quads for " + route.stage);
            try (mesh) { vertices = NativePackWeather.geometry(mesh.vertexBuffer()); }
        }

        var depth = targets.depthView();
        var diffuse = client.getTextureManager().getTexture(border != null
                ? net.minecraft.client.renderer.WorldBorderRenderer.FORCEFIELD_LOCATION : route.layer.textureAtlasLocation());
        var diffuseView = (VulkanGpuTextureView) Textures.view(diffuse);
        var modelView = new Matrix4f().set(frame.viewRotation());
        var projection = NativePackSky.gbuffersProjection(frame.projection(), frame.zeroToOneDepth());
        byte[] uniforms = LiveFrameUniforms.encode(bindings.requiredUniforms(), route.stage, name -> switch (name) {
            case "urTranslator_modelView" -> matrix(modelView);
            case "urTranslator_modelViewProjection" -> matrix(new Matrix4f(projection).mul(modelView));
            case "urTranslator_projection" -> matrix(projection);
            case "urTranslator_normalMatrix" -> UniformBlockWriter.floats(modelView.normal(new Matrix3f()).get(new float[9]));
            case "urTranslator_textureMatrix0" -> matrix(border != null ? border.textureMatrix() : new Matrix4f());
            // Iris reports no atlas for the forcefield texture, so the pack takes its non-atlas branches.
            case "atlasSize" -> border != null ? UniformBlockWriter.ints(0, 0) : null;
            case "urTranslator_textureMatrix1" -> UniformBlockWriter.floats(TerrainDrawUniforms.lightmapMatrix());
            case "urTranslator_viewportHeight" -> UniformBlockWriter.floats(depth.getHeight(0));
            case "renderStage" -> UniformBlockWriter.ints(renderStage);
            // TEXTURED uses Iris's non-zero alpha test; particles use one tenth.
            case LegacyShaderTranslator.SHADOW_ALPHA_REFERENCE -> UniformBlockWriter.floats(border != null ? 0.0001f : 0.1f);
            default -> null;
        }, live);

        var resources = new LinkedHashMap<>(shared.resources());
        byte[] indices = NativePackShadowRaster.quadIndices(vertices.length, false, NativePackWeather.STRIDE);
        var vertex = memory.geometry("live particle vertices", vertices, observer.enabled());
        var index = memory.geometry(indices);
        resources.put(bindings.requiredUniforms().name(), memory.uniform(uniforms).uniform());
        resources.put("tex", image(diffuseView, atlasSampler == null ? (VulkanGpuSampler) Textures.sampler(diffuse) : atlasSampler));
        MaterialTextures.bind(resources, bindings.descriptors(), diffuseView);

        var descriptors = memory.descriptors(bindings, resources);
        var graphics = pipelines.get(route);
        if (!noted) {
            noted = true;
            observer.module(route.stage + ".vert", program.vertex().module().spirv());
            observer.module(route.stage + ".frag", program.fragment().module().spirv());
        }
        targets.captureOpaqueVertexBuffer(vertex.buffer(), route.stage + "-vertices");
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            shared.copy(commands, stack);
            if (border == null) GraphicsPipelines.recordIndexedScene(commands, stack, graphics, descriptors, vertex, index,
                    0, indices.length / Integer.BYTES, views, depth);
            else for (int direction : border.directions())
                GraphicsPipelines.recordIndexedScene(commands, stack, graphics, descriptors, vertex, index,
                        6 * direction, 6, views, depth);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not end particle draw");
            encoder.execute(commands);
        }
        if (!observer.enabled()) return Map.of("status", "LIVE");
        targets.capture(route.stage + "-after", stage, program.targets());
        return Map.ofEntries(Map.entry("status", "LIVE"), Map.entry("program", program.vertex().resource()),
                Map.entry("texture", (border != null ? net.minecraft.client.renderer.WorldBorderRenderer.FORCEFIELD_LOCATION
                        : route.layer.textureAtlasLocation()).toString()),
                Map.entry("atlasImage", NativeOverworldFullscreen.id((VulkanGpuTexture) diffuseView.texture())),
                Map.entry("atlasExtent", java.util.List.of(diffuseView.getWidth(0), diffuseView.getHeight(0), diffuseView.mipLevels())),
                Map.entry("atlasMaxLod", atlasSampler != null ? 0 : "game sampler"),
                Map.entry("indices", indices.length / Integer.BYTES), Map.entry("vertexSha256", PackPrepareProgram.hash(vertices)),
                Map.entry("depthFunction", "GREATER_OR_EQUAL"), Map.entry("depthWrite", true),
                Map.entry("alphaReference", border != null ? 0.0001f : 0.1f), Map.entry("blend", border != null || route.layer.translucent()),
                Map.entry("blendSlots", blend), Map.entry("cull", border != null ? "NONE" : "BACK"), Map.entry("targets", program.targets()));
    }

    private static UniformBlockWriter.Value matrix(Matrix4f value) {
        return UniformBlockWriter.floats(value.get(new float[16]));
    }

    private NativeGraphicsDescriptors.ImageResource image(VulkanGpuTextureView view, VulkanGpuSampler sampler) {
        if (view.texture().getFormat() != com.mojang.renderpearl.api.GpuFormat.RGBA8_UNORM)
            throw new IllegalStateException("Unexpected particle image format " + view.texture().getFormat());
        return new NativeGraphicsDescriptors.ImageResource(backend.vkDevice(), view.vkImageView(), sampler.vkSampler(),
                VK_IMAGE_LAYOUT_GENERAL, new NativeGraphicsBindings.ImageMetadata(NativeGraphicsBindings.Dimension.D2,
                NativeGraphicsBindings.Scalar.FLOAT, "rgba8", false, false, view.getWidth(0), view.getHeight(0), 1, 1, 1), view);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (atlasSampler != null) atlasSampler.close();
        encoder.queueForDestroy(this);
    }

    @Override public void destroy() {
        pipelines.destroy();
        retired = true;
    }

    boolean retired() { return retired; }
}
