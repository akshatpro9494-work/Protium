package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Textures;
import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import dev.unifiedrenderer.integration.scene.ResidentTerrainLayout;
import dev.unifiedrenderer.integration.scene.TerrainMeshInputs.Layer;
import dev.unifiedrenderer.profiling.FrameTimeline;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Group;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import net.minecraft.client.Minecraft;
import net.minecraft.data.AtlasIds;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkRenderingAttachmentInfoKHR;
import org.lwjgl.vulkan.VkRenderingInfoKHR;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdBeginRenderingKHR;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR;
import static org.lwjgl.vulkan.VK10.*;

/** Draws the terrain that lives in GPU memory with the pack's terrain and water programs. */
final class NativePackTerrain implements AutoCloseable, Destroyable {
    /** Finds the visible pixels of opaque terrain first, so that hidden ones are not lit. */
    private static final boolean DEPTH_FIRST = Boolean.parseBoolean(System.getProperty("unifiedrenderer.terrainDepthFirst", "true"));
    private static final boolean WATER_GEOMETRY_EVIDENCE = Boolean.getBoolean("unifiedrenderer.waterGeometryEvidence");
    private static final int PROOF_STRIDE = NativePackShadowRaster.SCENE_STRIDE;

    private interface Geometry { void record(VkCommandBuffer commands, MemoryStack stack, long pipelineLayout); }

    /** A layer whose depths are drawn before its colors. */
    private record Depths(Draws draws, Map<String, UniformBlockWriter.Value> uniforms, Geometry geometry) {}
    private record DepthDraw(GraphicsPipelines.Graphics graphics, DescriptorBinding set, Geometry geometry) {}

    /** A program at its place in the frame. */
    private final class Draws {
        final String name;
        final PackTerrainSceneProgram.Compiled program;
        final NativeGraphicsBindings.Plan bindings;
        final NativePackInputs.Bound inputs;
        final List<VulkanGpuTextureView> attachments;
        private final SettledPipeline pipeline;
        /** Null unless the depths are drawn first; then the colors are drawn only where they stay visible. */
        private final byte[] depthFragment;
        private final SettledPipeline depthPipeline;
        /** Null for a pipeline with a vertex shader. */
        private final TerrainMeshes meshes;
        private final List<Boolean> blend;

        Draws(String name, OverworldFrameSchedule.Stage stage, PackTerrainSceneProgram.Compiled program, List<Boolean> blend, TerrainMeshes meshes, boolean depthFirst) {
            this.meshes = meshes;
            this.name = name;
            this.program = program;
            this.blend = blend;
            depthFragment = depthFirst ? program.depth().orElseThrow().spirv() : null;
            var plan = NativeGraphicsBindings.compile(program.contract(), program.vertex().usage(), program.fragment().usage(), limits, UniformLayout.OPTIMIZED_SUBSET);
            bindings = meshes == null ? plan : plan.withMeshShader();
            NativeGraphicsBindings.validateColorAttachmentCount(bindings, program.targets().size());
            attachments = targets.attachments(stage, program.targets());
            inputs = shared.bind(name, stage, Group.GBUFFERS, bindings, program.contract(), Set.of("tex", PackTerrainSceneProgram.WATER_MASK),
                    program.targets().stream().map(stage::current).toList(), true);
            var depth = targets.depthView();
            int width = depth.getWidth(0), height = depth.getHeight(0);
            var formats = attachments.stream().mapToInt(view -> VulkanConst.toVk(view.texture().getFormat())).toArray();
            pipeline = new SettledPipeline(name, device, encoder, bindings, program.fragment().module().spirv(), (graphics, layout) -> {
                if (meshes != null) GraphicsPipelines.createMeshPipeline(device, graphics, program, meshes, layout, width, height, formats);
                else if (depthFragment != null) GraphicsPipelines.createTerrainPipeline(device, graphics, program, program.fragment().module().spirv(),
                        layout, ResidentTerrainLayout.STRIDE, ResidentTerrain.attributes(program.vertex()), width, height, formats, GraphicsPipelines.SceneMode.VISIBLE);
                else GraphicsPipelines.createSceneRasterPipeline(device, graphics, program, layout, ResidentTerrainLayout.STRIDE,
                        ResidentTerrain.attributes(program.vertex()), width, height, formats, true, VK_CULL_MODE_BACK_BIT, blend);
            });
            // The layout of the meshes goes together with this object, so nothing may still be made from it then.
            if (meshes != null) pipeline.await();
            depthPipeline = depthFragment == null ? null : new SettledPipeline(name + " depth", device, encoder, bindings, depthFragment, (graphics, layout) ->
                    GraphicsPipelines.createTerrainPipeline(device, graphics, program, depthFragment, layout, ResidentTerrainLayout.STRIDE,
                            ResidentTerrain.attributes(program.vertex()), width, height, formats, GraphicsPipelines.SceneMode.DEPTH));
        }

        /** Whether the first draw would not wait for the driver. */
        boolean ready() { return pipeline.ready() && (depthPipeline == null || depthPipeline.ready()); }

        private byte[] block(Map<String, UniformBlockWriter.Value> uniforms) {
            return LiveFrameUniforms.encode(bindings.requiredUniforms(), name, member -> null, uniforms);
        }

        private DescriptorBinding set(FrameMemory memory, byte[] block) {
            var scope = new LinkedHashMap<>(inputs.resources());
            var atlas = atlas();
            scope.put("tex", atlas);
            if (bindings.descriptors().stream().anyMatch(binding -> binding.name().equals(PackTerrainSceneProgram.WATER_MASK)))
                scope.put(PackTerrainSceneProgram.WATER_MASK, NativePackResources.image(device, targets.waterMaskView(), samplers.get(false, false, false, 1), true));
            MaterialTextures.bind(scope, bindings.descriptors(), (VulkanGpuTextureView) atlas.lifetimeAnchor());
            scope.put(bindings.requiredUniforms().name(), memory.uniform(block).uniform());
            return memory.descriptors(bindings, scope);
        }

        /**
         * @param draws  what is drawn, for the statistics
         * @param depths what is drawn first without colors
         * @param second what follows once the depths of {@code geometry} are known, or null
         */
        void record(String draws, FrameMemory memory, Map<String, UniformBlockWriter.Value> uniforms, List<Depths> depths, Geometry geometry, Geometry second,
                    BiConsumer<VkCommandBuffer, MemoryStack> after) {
            var block = block(uniforms);
            var set = set(memory, block);
            var depth = targets.depthView();
            int width = depth.getWidth(0), height = depth.getHeight(0);
            var graphics = pipeline.select(block);
            var first = new ArrayList<DepthDraw>(depths.size());
            for (var layer : depths) {
                var values = layer.draws().block(layer.uniforms());
                first.add(new DepthDraw(layer.draws().depthPipeline.select(values), layer.draws().set(memory, values), layer.geometry()));
            }
            var commands = encoder.allocateAndBeginTransientCommandBuffer();
            try (var stack = MemoryStack.stackPush()) {
                VulkanCommandEncoder.memoryBarrier(commands, stack);
                inputs.copy(commands, stack);
                if (statistics != null) statistics.prepare(commands, draws);
                var colors = VkRenderingAttachmentInfoKHR.calloc(attachments.size(), stack);
                for (int i = 0; i < attachments.size(); i++) NativeFeatureDraws.attachment(colors.get(i), attachments.get(i));
                var depthInfo = VkRenderingAttachmentInfoKHR.calloc(stack);
                NativeFeatureDraws.attachment(depthInfo, depth);
                var info = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1).pColorAttachments(colors).pDepthAttachment(depthInfo);
                info.renderArea().extent().set(width, height);
                if (!first.isEmpty()) {
                    // The colors follow in a scope of their own, so that the statistics count only them.
                    vkCmdBeginRenderingKHR(commands, info);
                    for (var draw : first) {
                        vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, draw.graphics().pipeline);
                        draw.set().bind(commands, draw.graphics().layout);
                        draw.geometry().record(commands, stack, draw.graphics().layout);
                    }
                    vkCmdEndRenderingKHR(commands);
                    VulkanCommandEncoder.memoryBarrier(commands, stack);
                }
                if (statistics != null) statistics.begin(commands);
                for (var part = geometry; part != null; part = part == second ? null : second) {
                    if (part == second) meshes.reduce(commands, depth);
                    vkCmdBeginRenderingKHR(commands, info);
                    vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, graphics.pipeline);
                    set.bind(commands, graphics.layout);
                    part.record(commands, stack, graphics.layout);
                    vkCmdEndRenderingKHR(commands);
                }
                if (statistics != null) statistics.end(commands);
                VulkanCommandEncoder.memoryBarrier(commands, stack);
                after.accept(commands, stack);
                if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not record " + name);
                encoder.execute(commands);
            }
        }
    }

    /** {@code proofVertex} is the first vertex in the expanded stream of the geometry evidence. */
    private record WaterDraw(String section, VulkanGpuBuffer indices, long indexOffset, int indexBytes,
                             ResidentTerrain.SectionDraw geometry, int proofVertex) {
        int indexCount() { return geometry.quads() * 6; }
    }

    private final com.mojang.renderpearl.api.device.GpuDevice frontend = RenderSystem.getDevice();
    private final com.mojang.renderpearl.backend.vulkan.VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final org.lwjgl.vulkan.VkDevice device = backend.vkDevice();
    private final NativeSamplers samplers = new NativeSamplers(device);
    private final NativeOverworldTargets targets;
    private final NativePackInputs shared;
    private final NativeGraphicsBindings.Limits limits;
    private final TerrainMeshes meshes;
    /** Of the frame that is recorded. */
    private TerrainMeshes.View meshView;
    /** {@code cutout} is the same as {@code opaque} unless the pack has a program of its own for it. */
    private final Draws opaque, cutout, water;
    /** Null unless pass times are measured. */
    private final DrawStatistics statistics = FrameTimeline.ENABLED ? new DrawStatistics(device, 3) : null;
    private final List<VulkanGpuBuffer> depthReadbacks = new ArrayList<>();
    private VulkanGpuBuffer waterVertexProof, waterIndexProof;
    private boolean waterGeometryCaptured, closed, destroyed;

    /**
     * @param cutout null when the pack draws all opaque terrain with one program
     * @param water null when the game draws the water
     */
    NativePackTerrain(NativeOverworldTargets targets, NativePackInputs shared, PackTerrainSceneProgram.Compiled opaque,
                      PackTerrainSceneProgram.Compiled cutout, PackTerrainSceneProgram.Compiled water, NativeGraphicsBindings.Limits limits) {
        this.targets = targets;
        this.shared = shared;
        this.limits = limits;
        meshes = TerrainMeshes.ENABLED && cutout == null && opaque.mesh().isPresent() ? new TerrainMeshes(device, targets.depthView().getWidth(0), targets.depthView().getHeight(0)) : null;
        // Depths of both layers are drawn over the same attachments.
        boolean depthFirst = DEPTH_FIRST && meshes == null && opaque.depth().isPresent()
                && (cutout == null || cutout.depth().isPresent() && cutout.targets().equals(opaque.targets()));
        var stage = targets.stage(OverworldFrameSchedule.TERRAIN_SOLID);
        this.opaque = new Draws("terrain", stage, opaque, List.of(), meshes, depthFirst);
        this.cutout = cutout == null ? this.opaque : new Draws("terrain with holes", stage, cutout, List.of(), null, depthFirst);
        this.water = water == null ? null : new Draws("water", targets.stage(OverworldFrameSchedule.WATER), water, water.blended(), null, false);
    }

    /** Whether the first frame would not wait for the driver. */
    boolean ready() { return opaque.ready() && cutout.ready() && (water == null || water.ready()); }

    private NativeGraphicsDescriptors.ImageResource atlas() {
        var view = (VulkanGpuTextureView) Textures.view(Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS));
        return NativePackResources.image(device, view, samplers.get(false, true, false, view.texture().getMipLevels()), false);
    }

    private static float[] clip(Map<String, UniformBlockWriter.Value> uniforms) {
        var projection = new Matrix4f().set(((UniformBlockWriter.FloatValue) uniforms.get("urTranslator_projection")).components());
        return projection.mul(new Matrix4f().set(((UniformBlockWriter.FloatValue) uniforms.get("urTranslator_modelView")).components())).get(new float[16]);
    }

    /**
     * @param layer  solid, and then cutout
     * @param values of every layer
     */
    Map<String, Object> record(FrameMemory memory, ResidentTerrain.Frame geometry, Layer layer, Map<Layer, Map<String, UniformBlockWriter.Value>> values) {
        var sections = geometry.scene(layer);
        var uniforms = values.get(layer);
        boolean solid = layer == Layer.SOLID, culled = meshes != null && TerrainMeshes.CULLING && geometry.cullable();
        if (meshes != null && solid) meshView = geometry.view(clip(uniforms), targets.depthView().getWidth(0), targets.depthView().getHeight(0));
        int first = !culled ? TerrainMeshShader.ALL : solid ? TerrainMeshShader.SEEN_BEFORE : TerrainMeshShader.SEEN;
        // Each layer with its own values: they decide which pixels it discards.
        var depths = !solid || opaque.depthFragment == null ? List.<Depths>of() : Stream.of(Layer.SOLID, Layer.CUTOUT).map(drawn ->
                new Depths(drawn == Layer.SOLID ? opaque : cutout, values.get(drawn), (commands, stack, layout) -> geometry.drawScene(commands, stack, drawn))).toList();
        var program = solid ? opaque : cutout;
        program.record(layer.name().toLowerCase(java.util.Locale.ROOT), memory, uniforms, depths, (commands, stack, layout) -> {
            if (meshes != null) geometry.drawMeshes(meshes, commands, layout, sections, meshView, first);
            else geometry.drawScene(commands, stack, layer);
        }, culled && solid ? (commands, stack, layout) -> geometry.drawMeshes(meshes, commands, layout, sections, meshView, TerrainMeshShader.NEWLY_SEEN)
                : null, (commands, stack) -> { });
        if (!targets.observer.enabled()) return Map.of();
        targets.capture("terrain-" + layer.name(), targets.stage(OverworldFrameSchedule.TERRAIN_SOLID), program.program.targets());
        if (layer == Layer.CUTOUT) {
            var depth = targets.depth();
            var readback = (VulkanGpuBuffer) frontend.createBuffer(() -> "Unified terrain depth proof", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ,
                    (long) depth.getWidth(0) * depth.getHeight(0) * Float.BYTES);
            Gpu.copy(frontend.createCommandEncoder(), depth, readback, 0, () -> {}, 0);
            depthReadbacks.add(readback);
        }
        return Map.of("indices", sections.indexCount(), "targets", program.program.targets());
    }

    /** The draws of one frame's water, back to front, and the vertices that prove them if asked for. */
    record Water(List<WaterDraw> draws, byte[] proof) {}

    /** The game keeps the sorted indices where they are until its next upload, so they outlive the lock on its sections. */
    Water waterDraws(MinecraftFrameInputs.Snapshot snapshot, ResidentTerrain.Frame terrain) {
        boolean proven = WATER_GEOMETRY_EVIDENCE && targets.observer.enabled() && !waterGeometryCaptured;
        var proof = new ByteArrayOutputStream();
        var draws = new ArrayList<WaterDraw>();
        // Minecraft reverses both the translucent buffer groups and the draws within those groups.
        for (var section : terrain.scene(Layer.TRANSLUCENT).draws().reversed()) {
            var mesh = section.binding();
            mesh.withDraw(Layer.TRANSLUCENT, snapshot, draw -> {
                var nativeDraw = draw.nativeDraw();
                var slice = draw.nativeBuffers();
                if (!nativeDraw.hasCustomIndexBuffer() || !(slice.indexBuffer() instanceof VulkanGpuBuffer sorted))
                    throw new IllegalStateException("Translucent terrain requires the live sorted index buffer");
                if (section.quads() * 6 != nativeDraw.indexCount())
                    throw new IllegalStateException("Sorted water indices and resident vertex count differ");
                int proofVertex = proof.size() / PROOF_STRIDE;
                if (proven) {
                    var atlas = atlas().metadata();
                    proof.writeBytes(NativePackShadowRaster.captureSceneVertices(draw, atlas.width(), atlas.height(), 1f));
                }
                var g = mesh.generation();
                draws.add(new WaterDraw(proven ? ShadowRasterSectionRoster.key("TRANSLUCENT", g.sectionX(), g.sectionY(), g.sectionZ()) : "",
                        sorted, slice.indexBufferOffset(), nativeDraw.indexType().bytes, section, proofVertex));
            });
        }
        return new Water(draws, proven ? proof.toByteArray() : null);
    }

    Map<String, Object> recordWater(FrameMemory memory, Water water, ResidentTerrain.Frame terrain, Map<String, UniformBlockWriter.Value> uniforms) {
        var draws = water.draws();
        if (draws.isEmpty() && !terrain.hasFarWater()) return Map.of("status", "NOT RUN", "reason", "No visible water");
        boolean proven = water.proof() != null;
        var proofVertices = proven ? upload("water vertex evidence", GpuBuffer.USAGE_COPY_SRC, water.proof()) : null;
        try {
            this.water.record("water", memory, uniforms, List.of(), (commands, stack, layout) -> {
                terrain.drawFarWater(commands, stack);
                draw(commands, stack, terrain, draws);
            }, null,
                    (commands, stack) -> { if (proven) captureWaterGeometry(commands, stack, proofVertices, draws); });
        } finally {
            if (proofVertices != null) proofVertices.close();
        }
        if (!targets.observer.enabled()) return Map.of("status", "LIVE");
        targets.capture("water-after", targets.stage(OverworldFrameSchedule.WATER), this.water.program.targets());
        return Map.of("status", "LIVE", "blend", this.water.blend, "targets", this.water.program.targets(), "draws", draws.stream().map(draw -> Map.of(
                "section", draw.section(), "count", draw.indexCount(), "indexBytes", draw.indexBytes(), "proofVertex", draw.proofVertex())).toList());
    }

    private static void draw(VkCommandBuffer commands, MemoryStack stack, ResidentTerrain.Frame terrain, List<WaterDraw> draws) {
        terrain.bindRows(commands, stack);
        var vertices = stack.mallocLong(1);
        var vertexOffset = stack.longs(0);
        VulkanGpuBuffer bound = null;
        for (var draw : draws) {
            var geometry = draw.geometry();
            if (bound != geometry.vertices()) {
                bound = geometry.vertices();
                vkCmdBindVertexBuffers(commands, 0, vertices.put(0, bound.vkBuffer()), vertexOffset);
            }
            vkCmdBindIndexBuffer(commands, draw.indices().vkBuffer(), draw.indexOffset(),
                    draw.indexBytes() == Integer.BYTES ? VK_INDEX_TYPE_UINT32 : VK_INDEX_TYPE_UINT16);
            vkCmdDrawIndexed(commands, draw.indexCount(), 1, 0, geometry.baseVertex(), geometry.row());
        }
    }

    private void captureWaterGeometry(VkCommandBuffer commands, MemoryStack stack, VulkanGpuBuffer vertices, List<WaterDraw> draws) {
        long indexSize = draws.stream().mapToLong(draw -> (long) draw.indexBytes() * draw.indexCount()).sum();
        int usage = GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ;
        waterVertexProof = (VulkanGpuBuffer) frontend.createBuffer(() -> "Unified water vertex proof", usage, vertices.size());
        waterIndexProof = (VulkanGpuBuffer) frontend.createBuffer(() -> "Unified water index proof", usage, indexSize);
        var copy = VkBufferCopy.calloc(1, stack);
        copy.get(0).size(vertices.size());
        vkCmdCopyBuffer(commands, vertices.vkBuffer(), waterVertexProof.vkBuffer(), copy);
        long offset = 0;
        for (var draw : draws) {
            if ((draw.indices().usage() & GpuBuffer.USAGE_COPY_SRC) == 0) throw new IllegalStateException("Live water indices cannot be copied");
            long size = (long) draw.indexBytes() * draw.indexCount();
            copy.get(0).srcOffset(draw.indexOffset()).dstOffset(offset).size(size);
            vkCmdCopyBuffer(commands, draw.indices().vkBuffer(), waterIndexProof.vkBuffer(), copy);
            offset += size;
        }
        GraphicsPipelines.hostBarrier(commands, waterVertexProof);
        GraphicsPipelines.hostBarrier(commands, waterIndexProof);
        waterGeometryCaptured = true;
    }

    Map<String, Object> writeWaterGeometry(Path root) throws IOException {
        if (waterVertexProof == null || waterIndexProof == null) throw new IllegalStateException("The requested water geometry readbacks are missing");
        try {
            return Map.of("vertexStride", PROOF_STRIDE, "vertices", write(root, "water-vertices.bin", waterVertexProof),
                    "indices", write(root, "water-indices.bin", waterIndexProof));
        } finally {
            releaseWaterGeometry();
        }
    }

    private void releaseWaterGeometry() {
        if (waterVertexProof != null) waterVertexProof.close();
        if (waterIndexProof != null) waterIndexProof.close();
        waterVertexProof = null;
        waterIndexProof = null;
    }

    List<Map<String, Object>> writeDepthProof(Path root) throws IOException {
        var proof = new ArrayList<Map<String, Object>>();
        for (var buffer : depthReadbacks) proof.add(write(root, "persistent-depth-" + proof.size() + ".bin", buffer));
        return List.copyOf(proof);
    }

    private static Map<String, Object> write(Path root, String name, VulkanGpuBuffer buffer) throws IOException {
        byte[] bytes = new byte[Math.toIntExact(buffer.size())];
        try (var mapping = buffer.map(true, false)) { mapping.data().get(bytes); }
        Files.write(root.resolve(name), bytes, StandardOpenOption.CREATE_NEW);
        return Map.of("file", name, "bytes", bytes.length, "sha256", PackPrepareProgram.hash(bytes));
    }

    private VulkanGpuBuffer upload(String name, int usage, byte[] bytes) {
        var buffer = (VulkanGpuBuffer) frontend.createBuffer(() -> "Unified terrain " + name, usage | GpuBuffer.USAGE_MAP_WRITE, bytes.length);
        try (var mapping = buffer.map(false, true)) { mapping.data().put(bytes); }
        return buffer;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        encoder.queueForDestroy(this);
        if (meshes != null) meshes.close();
        depthReadbacks.forEach(GpuBuffer::close);
        releaseWaterGeometry();
    }

    @Override public void destroy() {
        for (var draws : new LinkedHashSet<>(java.util.Arrays.asList(opaque, cutout, water))) {
            if (draws == null) continue;
            draws.pipeline.destroy();
            if (draws.depthPipeline != null) draws.depthPipeline.destroy();
        }
        if (meshes != null) meshes.destroy();
        if (statistics != null) statistics.destroy();
        samplers.destroy();
        destroyed = true;
    }

    boolean destroyed() { return destroyed; }
}
