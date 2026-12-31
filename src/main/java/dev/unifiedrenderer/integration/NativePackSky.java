package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.unifiedrenderer.game.Textures;
import dev.unifiedrenderer.game.WorldState;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.IndexType;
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
import dev.unifiedrenderer.integration.mixin.SkyRendererAccess;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Group;
import dev.unifiedrenderer.shader.runtime.PackOverworldSkyProgram;
import dev.unifiedrenderer.shader.runtime.PackOverworldSkyProgram.Draw;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.world.level.dimension.DimensionType;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkRenderingAttachmentInfoKHR;
import org.lwjgl.vulkan.VkRenderingInfoKHR;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.lwjgl.vulkan.KHRDynamicRendering.*;
import static org.lwjgl.vulkan.VK10.*;

/** Borrows Minecraft's sky meshes and records the pack programs into the resident scene targets. */
final class NativePackSky implements Destroyable, AutoCloseable {
    private final com.mojang.renderpearl.backend.vulkan.VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final PackOverworldSkyProgram.Compiled programs;
    private final EarlyPipelines<Draw> pipelines;
    /** One of the two programs at its place in the frame. */
    private record Placed(NativeGraphicsBindings.Plan bindings, NativePackInputs.Bound inputs, List<VulkanGpuTextureView> attachments) {}
    /** By whether the draw has a texture. */
    private final Map<Boolean, Placed> placed = new ConcurrentHashMap<>();
    private final java.util.Set<Draw> described = java.util.EnumSet.noneOf(Draw.class);
    private final FrameObserver observer;
    private final NativeOverworldTargets targets;
    private final OverworldFrameSchedule.Stage stage;
    private final NativePackInputs inputs;
    private final NativeGraphicsBindings.Limits limits;
    private VulkanGpuBuffer horizon;
    private int horizonRadius;
    private boolean closed;
    private boolean retired;

    NativePackSky(PackOverworldSkyProgram.Compiled programs, NativeOverworldTargets targets, NativePackInputs inputs,
                  NativeGraphicsBindings.Limits limits, FrameObserver observer) {
        this.programs = programs;
        this.targets = targets;
        this.inputs = inputs;
        this.limits = limits;
        stage = targets.stage(OverworldFrameSchedule.SKY);
        this.observer = observer;
        int width = targets.depthView().getWidth(0), height = targets.depthView().getHeight(0);
        pipelines = new EarlyPipelines<>(backend.vkDevice(), draw -> placed(draw).bindings(), (draw, graphics, layout) -> {
            var program = programs.program(draw);
            var shape = Shape.of(draw);
            var state = rasterState(draw, shape.topology());
            GraphicsPipelines.createSkyRasterPipeline(backend.vkDevice(), graphics, program.vertex(), program.fragment(), layout, shape.stride(),
                    attributes(program, shape.color()), width, height,
                    placed(draw).attachments().stream().mapToInt(output -> VulkanConst.toVk(output.texture().getFormat())).toArray(),
                    program.targets().stream().map(target -> state.blend() && !program.unblended().contains(target)).toList(), state);
        });
        pipelines.prepare(expected(Minecraft.getInstance().level.dimensionType()));
    }

    /** Whether the first draws would not wait for the driver. */
    boolean ready() { return pipelines.settled(); }

    /** What a sky of the dimension can draw. */
    private List<Draw> expected(DimensionType dimension) {
        boolean overworld = dimension.skybox() == DimensionType.Skybox.OVERWORLD;
        var draws = new ArrayList<Draw>();
        if (programs.skyDisc() && (overworld || dimension.hasSkyLight())) draws.add(Draw.HORIZON);
        if (dimension.skybox() == DimensionType.Skybox.END) draws.addAll(List.of(Draw.END_SKY, Draw.END_FLASH));
        if (!overworld) return draws;
        if (programs.skyDisc()) draws.addAll(List.of(Draw.SKY, Draw.VOID));
        draws.add(Draw.SUNSET);
        if (programs.sun()) draws.add(Draw.SUN);
        if (programs.moon()) draws.add(Draw.MOON);
        if (programs.stars()) draws.add(Draw.STARS);
        return draws;
    }

    private Placed placed(Draw draw) {
        return placed.computeIfAbsent(draw.textured(), unused -> {
            var program = programs.program(draw);
            var plan = NativeGraphicsBindings.compile(program.contract(), program.vertex().usage(), program.fragment().usage(), limits, UniformLayout.OPTIMIZED_SUBSET);
            NativeGraphicsBindings.validateColorAttachmentCount(plan, program.targets().size());
            return new Placed(plan, inputs.bind("sky", stage, Group.GBUFFERS, plan, program.contract(), java.util.Set.of("tex"),
                    program.targets().stream().map(stage::current).toList(), true), targets.attachments(stage, program.targets()));
        });
    }

    private final QuadIndices quadIndices = new QuadIndices();

    /** The vertices the game has for a draw: their size, how they form triangles, and where their color is. */
    private record Shape(int stride, int topology, int color) {
        /** {@code color} when the vertices have none and the draw has one tint. */
        static final int TINT = -1;

        static Shape of(Draw draw) {
            return switch (draw) {
                case HORIZON, SKY, VOID -> new Shape(12, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN, TINT);
                case SUNSET -> new Shape(16, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_FAN, 12);
                case SUN, MOON, END_FLASH -> new Shape(20, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, TINT);
                case STARS -> new Shape(12, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, TINT);
                case END_SKY -> new Shape(24, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST, 20);
            };
        }
    }

    private record Mesh(VulkanGpuBuffer vertices, VulkanGpuBuffer indices, IndexType indexType, int count, int baseVertex) {
        static Mesh arrays(GpuBuffer vertices, int count) { return new Mesh((VulkanGpuBuffer) vertices, null, null, count, 0); }

        static Mesh quads(GpuBuffer vertices, QuadIndices indices, int count, int baseVertex) {
            return new Mesh((VulkanGpuBuffer) vertices, indices.holding(count), IndexType.INT, count, baseVertex);
        }
    }

    Map<String, Object> record(FrameMemory memory, LevelRenderer renderer, MinecraftFrameInputs.Snapshot frame,
                               Map<String, UniformBlockWriter.Value> liveValues, GameRenderedEnvironment.Frame rendered) throws IOException {
        var client = Minecraft.getInstance();
        var values = new LinkedHashMap<>(liveValues);
        float sunPathRotation = rendered.raw().sunPathRotation();
        var state = client.gameRenderer.gameRenderState().levelRenderState.skyRenderState;
        boolean overworld = state.skybox == DimensionType.Skybox.OVERWORLD;
        var mesh = (SkyRendererAccess) renderer.skyRenderer();
        var draws = new ArrayList<Map<String, Object>>();
        var view = new Matrix4f().set(frame.viewRotation());
        var projection = gbuffersProjection(frame.projection(), frame.zeroToOneDepth());
        // Iris adds its horizon wherever there is sky light, also without a sky.
        if (programs.skyDisc() && (overworld || client.level.dimensionType().hasSkyLight())) {
            var fog = ((UniformBlockWriter.FloatValue) values.get("fogColor")).components();
            int radius = Math.min(256, client.options.getEffectiveRenderDistance() * 16);
            if (horizon == null || horizonRadius != radius) {
                if (horizon != null) horizon.close();
                horizon = upload("live sky horizon mesh", GpuBuffer.USAGE_VERTEX, horizonVertices(radius));
                horizonRadius = radius;
            }
            var fan = RenderSystem.getSequentialBuffer(PrimitiveTopology.TRIANGLE_FAN);
            var horizonMesh = new Mesh(horizon, (VulkanGpuBuffer) fan.getBuffer(10), fan.type(), 10, 0);
            draws.add(draw(memory, Draw.HORIZON, horizonMesh, view, projection, new Vector4f(fog[0], fog[1], fog[2], 1),
                    values, mesh));
        }
        if (state.skybox == DimensionType.Skybox.END) {
            draws.add(draw(memory, Draw.END_SKY, Mesh.quads(mesh.unifiedRenderer$endSky(), quadIndices, 36, 0), view, projection, new Vector4f(1), values, mesh));
            if (state.endFlashIntensity > 1e-5f) {
                float light = state.endFlashIntensity;
                var flash = new Matrix4f(view).rotateY((float) Math.toRadians(180 - state.endFlashYAngle));
                draws.add(draw(memory, Draw.END_FLASH, Mesh.quads(mesh.unifiedRenderer$endFlash(), quadIndices, 6, 0),
                        celestial(flash, (float) Math.toRadians(-90 - state.endFlashXAngle), 60), projection, new Vector4f(light), values, mesh));
            }
        } else if (overworld) recordOverworld(memory, state, view, projection, sunPathRotation, values, mesh, draws);
        if (draws.isEmpty()) {
            if (state.skybox == DimensionType.Skybox.NONE) return Map.of("status", "NOT RUN", "reason", "The dimension has no sky");
            throw new IllegalStateException("The live sky has no supported draws");
        }
        targets.capture("sky-after", stage, programs.basic().targets());
        return Map.of("draws", draws, "worldClock", frame.defaultClockTime(), "sunAngle", state.sunAngle, "moonAngle", state.moonAngle,
                "moonPhase", state.moonPhase.index(), "sunPathRotation", sunPathRotation, "rainBrightness", state.rainBrightness);
    }

    /** Sky disc, sunrise, sun, moon, stars and the dark disc, in the order of the game. */
    private void recordOverworld(FrameMemory memory, SkyRenderState state, Matrix4f view, Matrix4f projection, float sunPathRotation,
                                 Map<String, UniformBlockWriter.Value> values, SkyRendererAccess mesh, List<Map<String, Object>> draws) throws IOException {
        if (programs.skyDisc()) {
            draws.add(draw(memory, Draw.SKY, Mesh.arrays(mesh.unifiedRenderer$topSky(), 10),
                    view, projection, new Vector4f(WorldState.sky(state), 1), values, mesh));
        }
        var sunrise = WorldState.sunrise(state);
        if (sunrise.w() > 0.001f) {
            float flip = Math.sin(state.sunAngle) < 0 ? (float) Math.PI : 0;
            var sunset = new Matrix4f(view).rotateX((float) (Math.PI / 2)).rotateZ((float) (Math.PI / 2) + flip)
                    .scale(1, 1, sunrise.w());
            var buffer = mesh.unifiedRenderer$sunrise();
            draws.add(draw(memory, Draw.SUNSET, Mesh.arrays(buffer, Math.toIntExact(buffer.size() / 16)),
                    sunset, projection, sunrise, values, mesh));
        }
        var orbit = new Matrix4f(view).rotateY((float) (-Math.PI / 2)).rotateZ((float) Math.toRadians(sunPathRotation));
        var bodyColor = new Vector4f(1, 1, 1, state.rainBrightness);
        if (programs.sun()) {
            draws.add(draw(memory, Draw.SUN, Mesh.quads(mesh.unifiedRenderer$sun(), quadIndices, 6, 0),
                    celestial(orbit, state.sunAngle, 30), projection, bodyColor, values, mesh));
        }
        if (programs.moon()) {
            draws.add(draw(memory, Draw.MOON, Mesh.quads(mesh.unifiedRenderer$moon(), quadIndices,
                            6, state.moonPhase.index() * 4),
                    celestial(orbit, state.moonAngle, 20), projection, bodyColor, values, mesh));
        }
        if (programs.stars() && state.starBrightness > 0) {
            float light = state.starBrightness;
            draws.add(draw(memory, Draw.STARS, Mesh.quads(mesh.unifiedRenderer$stars(), quadIndices,
                            mesh.unifiedRenderer$starIndexCount(), 0),
                    new Matrix4f(orbit).rotateX(state.starAngle), projection, new Vector4f(light, light, light, light),
                    values, mesh));
        }
        var dark = programs.skyDisc() ? WorldState.darkBelow(mesh, state) : null;
        if (dark != null) {
            draws.add(draw(memory, Draw.VOID, Mesh.arrays(dark, 10),
                    new Matrix4f(view).translate(0, 12, 0), projection, new Vector4f(0, 0, 0, 1), values, mesh));
        }
    }

    private static Matrix4f celestial(Matrix4fc orbit, float angle, float radius) {
        return new Matrix4f(orbit).rotateX(angle).translate(0, 100, 0).scale(radius, 1, radius);
    }

    /** Occludes the clear behind Minecraft's upper sky disc using the witnessed octagonal fan. */
    static byte[] horizonVertices(int radius) {
        if (radius < 1 || radius > 256) throw new IllegalArgumentException("Invalid horizon radius");
        var data = ByteBuffer.allocate(10 * 3 * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        data.putFloat(0).putFloat(-16).putFloat(0);
        for (int sector = 0; sector <= 8; sector++) {
            // The draw's angle is float-quantized before trigonometry.
            float angle = sector == 0 ? 0 : (float) (-sector * Math.PI / 4);
            data.putFloat((float) (radius * Math.cos(angle))).putFloat(16)
                    .putFloat((float) (radius * Math.sin(angle)));
        }
        return data.array();
    }

    /** The standard GL projection every gbuffers program sees; the translator maps its clip depth to reverse-Z. */
    static Matrix4f gbuffersProjection(float[] game, boolean zeroToOne) {
        return new Matrix4f().set(dev.unifiedrenderer.integration.inputs.LegacyCameraInputs.undoReversedZ(game, zeroToOne));
    }

    private Map<String, Object> draw(FrameMemory memory, Draw phase, Mesh mesh, Matrix4fc view, Matrix4fc projection, Vector4fc color,
                                     Map<String, UniformBlockWriter.Value> values, SkyRendererAccess game) throws IOException {
        var program = programs.program(phase);
        var place = placed(phase);
        var plan = place.bindings();
        var writer = new UniformBlockWriter(plan.requiredUniforms());
        var resolved = new LinkedHashMap<String, UniformBlockWriter.Value>();
        for (var member : plan.requiredUniforms().members()) {
            var value = switch (member.name()) {
                case "urTranslator_modelViewProjection" -> matrix(new Matrix4f(projection).mul(view));
                case "urTranslator_modelView" -> matrix(view);
                case "urTranslator_projection" -> matrix(projection);
                case "urTranslator_textureMatrix0" -> matrix(new Matrix4f());
                case "renderStage" -> UniformBlockWriter.ints(programs.stages().get(phase));
                case LegacyShaderTranslator.SHADOW_ALPHA_REFERENCE -> UniformBlockWriter.floats(0.0001f);
                default -> values.get(member.name());
            };
            if (value != null) {
                writer.set(member.name(), value);
                resolved.put(member.name(), value);
            } else throw LiveFrameUniforms.missing(member.name(), "sky");
        }
        byte[] bytes = writer.copyBytes();
        var tint = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        tint.putFloat(color.x()).putFloat(color.y()).putFloat(color.z()).putFloat(color.w());
        var ubo = memory.uniform(bytes);
        var colorBuffer = memory.geometry(tint.array());
        var resources = new LinkedHashMap<>(place.inputs().resources());
        resources.put(plan.requiredUniforms().name(), ubo.uniform());
        if (phase.textured() && plan.descriptors().stream().anyMatch(input -> input.name().equals("tex"))) resources.put("tex", phase == Draw.END_SKY ? texture(Textures.view(game.unifiedRenderer$endSkyTexture()), Textures.sampler(game.unifiedRenderer$endSkyTexture()))
                : texture(Textures.view(game.unifiedRenderer$celestialsAtlas()), Textures.sampler(game.unifiedRenderer$celestialsAtlas())));
        MaterialTextures.bind(resources, plan.descriptors(), null);
        var descriptors = memory.descriptors(plan, resources);
        var state = rasterState(phase, Shape.of(phase).topology());
        var graphics = pipelines.get(phase);
        if (described.add(phase)) writeModules(phase, program);
        recordDraw(graphics, descriptors, mesh, Shape.of(phase).color() == Shape.TINT ? colorBuffer : null, place);
        return Map.of("phase", phase.name(), "program", program.vertex().resource(), "count", mesh.count(), "baseVertex", mesh.baseVertex(),
                "vertexBuffer", Long.toHexString(mesh.vertices().vkBuffer()), "topology", state.topology(),
                "state", state, "uniformBytesSha256", observer.hash(bytes),
                "uniforms", resolved);
    }

    private void writeModules(Draw phase, PackOverworldSkyProgram.Program program) throws IOException {
        String name = phase.textured() ? "skytextured" : "skybasic";
        for (var stage : List.of(Map.entry("vert", program.vertex()), Map.entry("frag", program.fragment()))) {
            observer.module(name + "." + stage.getKey(), stage.getValue().module().spirv());
        }
    }

    private static List<GraphicsPipelines.Attribute> attributes(PackOverworldSkyProgram.Program program, int vertexColor) {
        var result = new ArrayList<GraphicsPipelines.Attribute>();
        for (var entry : program.vertex().usage().active()) {
            var declaration = entry.declaration();
            if (declaration.kind() != SpirvReflection.Kind.INPUT) continue;
            int location = declaration.location();
            result.add(switch (declaration.name()) {
                case "urTranslator_vertex" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32B32_SFLOAT, 0);
                case "urTranslator_color" -> vertexColor != Shape.TINT
                        ? new GraphicsPipelines.Attribute(location, VK_FORMAT_R8G8B8A8_UNORM, vertexColor)
                        : new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32B32A32_SFLOAT, 0, 1);
                case "urTranslator_texCoord0" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32_SFLOAT, 12);
                default -> throw new IllegalStateException("Unsupported sky vertex input " + declaration.name());
            });
        }
        return result;
    }

    private static GraphicsPipelines.SkyRasterState rasterState(Draw phase, int topology) {
        boolean endSky = phase == Draw.END_SKY, celestial = phase.textured() && !endSky;
        boolean blend = celestial || endSky || phase == Draw.SUNSET || phase == Draw.STARS;
        boolean skyDisc = phase == Draw.SKY || phase == Draw.HORIZON || phase == Draw.VOID;
        return new GraphicsPipelines.SkyRasterState(topology, skyDisc ? VK_COMPARE_OP_LESS_OR_EQUAL : VK_COMPARE_OP_GREATER_OR_EQUAL,
                !skyDisc, false, VK_CULL_MODE_BACK_BIT,
                blend, VK_BLEND_FACTOR_SRC_ALPHA, celestial ? VK_BLEND_FACTOR_ONE : VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA,
                VK_BLEND_FACTOR_ONE, VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
    }

    private NativeGraphicsDescriptors.ImageResource texture(GpuTextureView picture, GpuSampler filter) {
        var view = (VulkanGpuTextureView) picture;
        var sampler = (VulkanGpuSampler) filter;
        if (view.texture().getFormat() != GpuFormat.RGBA8_UNORM) throw new IllegalStateException("Unexpected sky texture format");
        return new NativeGraphicsDescriptors.ImageResource(backend.vkDevice(), view.vkImageView(), sampler.vkSampler(),
                VK_IMAGE_LAYOUT_GENERAL, new NativeGraphicsBindings.ImageMetadata(NativeGraphicsBindings.Dimension.D2,
                NativeGraphicsBindings.Scalar.FLOAT, "rgba8", false, false, view.getWidth(0), view.getHeight(0),
                1, view.mipLevels(), 1), view);
    }

    /** @param tint of all vertices, or null when each has its own color */
    private void recordDraw(GraphicsPipelines.Graphics graphics, DescriptorBinding descriptors, Mesh mesh,
                            FrameMemory.Slice tint, Placed place) {
        var depth = targets.depthView();
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            place.inputs().copy(commands, stack);
            var colors = VkRenderingAttachmentInfoKHR.calloc(place.attachments().size(), stack);
            for (int i = 0; i < colors.capacity(); i++) NativeFeatureDraws.attachment(colors.get(i), place.attachments().get(i));
            var depthInfo = VkRenderingAttachmentInfoKHR.calloc(stack);
            NativeFeatureDraws.attachment(depthInfo, depth);
            var info = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1)
                    .pColorAttachments(colors).pDepthAttachment(depthInfo);
            info.renderArea().extent().set(depth.getWidth(0), depth.getHeight(0));
            vkCmdBeginRenderingKHR(commands, info);
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, graphics.pipeline);
            descriptors.bind(commands, graphics.layout);
            if (tint == null) vkCmdBindVertexBuffers(commands, 0, stack.longs(mesh.vertices().vkBuffer()), stack.longs(0));
            else vkCmdBindVertexBuffers(commands, 0, stack.longs(mesh.vertices().vkBuffer(), tint.handle()), stack.longs(0, tint.offset()));
            if (mesh.indices() == null) vkCmdDraw(commands, mesh.count(), 1, mesh.baseVertex(), 0);
            else {
                vkCmdBindIndexBuffer(commands, mesh.indices().vkBuffer(), 0,
                        mesh.indexType().bytes == 2 ? VK_INDEX_TYPE_UINT16 : VK_INDEX_TYPE_UINT32);
                vkCmdDrawIndexed(commands, mesh.count(), 1, 0, mesh.baseVertex(), 0);
            }
            vkCmdEndRenderingKHR(commands);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not finish the native sky draw");
            encoder.execute(commands);
        }
    }

    private static UniformBlockWriter.Value matrix(Matrix4fc value) {
        return UniformBlockWriter.floats(value.get(new float[16]));
    }

    private static VulkanGpuBuffer upload(String name, int usage, byte[] bytes) {
        var buffer = (VulkanGpuBuffer) RenderSystem.getDevice().createBuffer(() -> name, usage | GpuBuffer.USAGE_MAP_WRITE, bytes.length);
        try (var mapping = buffer.map(false, true)) {
            mapping.data().put(bytes);
        }
        return buffer;
    }

    boolean retired() { return retired; }

    @Override public void close() {
        if (closed) return;
        closed = true;
        if (horizon != null) horizon.close();
        quadIndices.close();
        encoder.queueForDestroy(this);
    }

    @Override public void destroy() {
        pipelines.destroy();
        retired = true;
    }
}
