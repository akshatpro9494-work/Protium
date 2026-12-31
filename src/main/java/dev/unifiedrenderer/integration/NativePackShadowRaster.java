package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Pipelines;
import dev.unifiedrenderer.game.Textures;
import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.SpirvReflection;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.scene.LegacyTerrainPosition;
import dev.unifiedrenderer.integration.scene.ResidentTerrainLayout;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import dev.unifiedrenderer.integration.scene.TerrainDrawUniforms;
import dev.unifiedrenderer.integration.scene.TerrainReferenceInputs;
import dev.unifiedrenderer.integration.scene.TerrainMeshInputs.Layer;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.PackInputRules;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.PackShadowRasterProgram;
import dev.unifiedrenderer.shader.runtime.PackShadowTargetPlan;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.data.AtlasIds;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;

import static dev.unifiedrenderer.shader.runtime.PackShadowTargetPlan.ALL_DEPTH;
import static dev.unifiedrenderer.shader.runtime.PackShadowTargetPlan.OPAQUE_DEPTH;
import static org.lwjgl.vulkan.KHRDynamicRendering.*;
import static org.lwjgl.vulkan.VK10.*;

/** Overworld shadow raster and attachment readback, recorded on the game encoder. */
final class NativePackShadowRaster implements AutoCloseable, Destroyable {
    record TraceRange(String section, int firstIndex, int count) {}
    private record TraceWindow(String phase, String section, int firstIndex, int count, VulkanGpuBuffer bytes) {}
    private final List<TraceWindow> traceWindows = new ArrayList<>();
    private static final List<String> TRACE_ATTACHMENTS = List.of(ALL_DEPTH, "shadowcolor0", "shadowcolor1");
    static final List<String> ATTACHMENTS = List.of(ALL_DEPTH, OPAQUE_DEPTH, "shadowcolor0", "shadowcolor1");
    private static final int ATTRIBUTES = 8, STRIDE = (ATTRIBUTES * 4 - 1) * Float.BYTES;
    static final int SCENE_STRIDE = STRIDE + 5 * Float.BYTES;
    /** Custom images and buffers of the pack; its largest settings need 1.2 GB. */
    private static final long STORAGE_BUDGET = 3L << 30;
    private final com.mojang.renderpearl.api.device.GpuDevice frontend = RenderSystem.getDevice();
    private final VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final VkDevice device = backend.vkDevice();
    /** Of the terrain on the GPU, and of models. */
    private EarlyPipeline<GraphicsPipelines.Graphics> pipeline, modelPipeline;
    /** For models that are drawn from the game's vertices. */
    private EarlyPipeline<GraphicsPipelines.Graphics> gamePipeline;
    private GameModelVertices.Layout gameLayout;
    /** Of expanded vertices, which only tests draw. */
    private final GraphicsPipelines.Graphics expandedPipeline = new GraphicsPipelines.Graphics();
    /** How many shadow colors the program writes. */
    private int colors;
    private boolean preparesModels;
    private final List<GpuBuffer> buffers = new ArrayList<>();
    private final List<NativeGraphicsDescriptors> descriptors = new ArrayList<>();
    private final List<Long> samplers = new ArrayList<>();
    private final int size;
    private PackShadowTargets targets;
    private ResidentTerrain.Frame residentFrame;
    private GameShadowModelCasters modelCasters;
    private final QuadIndices modelIndices = new QuadIndices();
    private com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture untexturedWhite;
    private VulkanGpuTextureView untexturedWhiteView;
    private PackStorageResources storage;
    private NativeGraphicsBindings.Plan bindings;
    private Map<String, NativeGraphicsDescriptors.Resource> common;
    private NativePackResources fixed;
    private VulkanGpuBuffer readback;
    private GpuFence fence;
    private boolean closed;

    NativePackShadowRaster(int size) {
        this.size = size;
        require(Gpu.vulkan(frontend.createCommandEncoder()) == encoder && !Gpu.inPass(frontend.createCommandEncoder()),
                "Pack shadow raster requires the existing game Vulkan recording boundary");
        var features = RendererDiagnostics.graphicsStorageFeatures();
        require(features.vertexPipelineStoresAndAtomics() && features.fragmentStoresAndAtomics(), "Pack shadow raster requires enabled graphics storage");
    }

    // Flatten the already verified Sodium-facing terrain words to the translated legacy vertex ABI.
    static byte[] captureVertices(SceneTerrainInputs.Draw input, int width, int height) {
        return captureVertices(input, width, height, false, 0f);
    }

    static byte[] captureSceneVertices(SceneTerrainInputs.Draw input, int width, int height, float fade) {
        return captureVertices(input, width, height, true, fade);
    }

    private static byte[] captureVertices(SceneTerrainInputs.Draw input, int width, int height, boolean scene, float fade) {
        var packed = scene ? input.shadowMesh().sceneVertices(input.layer()) : input.shadowMesh().vertices(input.layer());
        var data = ByteBuffer.allocate(Math.multiplyExact(packed.remaining() / TerrainReferenceInputs.PACKED_VERTEX_BYTES,
                        scene ? SCENE_STRIDE : STRIDE))
                .order(ByteOrder.LITTLE_ENDIAN);
        var frame = input.frame();
        var position = LegacyTerrainPosition.draw(input.originX(), input.originY(), input.originZ(), frame.cameraX(), frame.cameraY(), frame.cameraZ());
        var region = position.regionOffset();
        var section = position.drawTranslation();
        float scaleX = TerrainDrawUniforms.textureShrink(width), scaleY = TerrainDrawUniforms.textureShrink(height);
        while (packed.hasRemaining()) ResidentTerrainLayout.expand(packed, data, region, section, scaleX, scaleY, scene, fade);
        input.validate();
        return data.array();
    }

    private record Range(long buffer, long offset) {
        Range(VulkanGpuBuffer buffer) { this(buffer.vkBuffer(), 0); }
        Range(FrameMemory.Slice slice) { this(slice.handle(), slice.offset()); }
    }
    /** Its own vertices, those of the game, or a list of sections that live in GPU memory. */
    private record Batch(Range vertices, Range indices, DescriptorBinding set, int indexCount,
                         ResidentTerrain.DrawList sections, GameModelVertices.Placed model) {
        Batch(Range vertices, Range indices, DescriptorBinding set, int indexCount) {
            this(vertices, indices, set, indexCount, null, null);
        }
    }
    private record Models(MinecraftFrameInputs.Snapshot frame, List<CompiledSectionMesh> terrain, NativeOverworldTargets targets, boolean capture) {}

    void record(PackShadowRasterProgram.Compiled program, PackShadowTargetPlan targetPlan, Path packPath,
                Map<Layer, byte[]> terrain, Map<Layer, Map<String, UniformBlockWriter.Value>> uniformValues,
                boolean reverseTranslucent) throws IOException {
        record(program, targetPlan, packPath, terrain, uniformValues, reverseTranslucent, List.of());
    }

    void record(PackShadowRasterProgram.Compiled program, PackShadowTargetPlan targetPlan, Path packPath,
                Map<Layer, byte[]> terrain, Map<Layer, Map<String, UniformBlockWriter.Value>> uniformValues,
                boolean reverseTranslucent, List<TraceRange> trace) throws IOException {
        require(targets == null && !terrain.isEmpty() && targetPlan.resolution() == size, "Expected one complete pack shadow frame");
        initialize(program, targetPlan, PackPictures.read(packPath, program.textures()));
        recordRasterFrame(null, program, terrain, null, uniformValues, reverseTranslucent, trace, null);
        captureAttachments();
    }

    void initialize(PackShadowRasterProgram.Compiled program, PackShadowTargetPlan targetPlan, PackPictures pictures) throws IOException {
        require(targets == null && targetPlan.resolution() == size, "Shadow raster is already initialized");
        targets = new PackShadowTargets(targetPlan);
        targets.clearForFrame();
        if (!program.storage().images().isEmpty()) {
            storage = new PackStorageResources(program.storage(), backend, encoder, STORAGE_BUDGET);
            var initial = encoder.allocateAndBeginTransientCommandBuffer();
            storage.recordInitialClear(initial);
            storage.append(initial);
        }
        fixed = new NativePackResources(program, pictures, storage, targets);
        if (!program.draws()) return;
        bindings = NativeGraphicsBindings.compile(program.contract(), program.vertex().usage(), program.fragment().usage(),
                deviceLimits(), UniformLayout.OPTIMIZED_SUBSET);
        if (!program.models().none() && program.modelVertex() != program.vertex()) {
            var models = NativeGraphicsBindings.compile(program.contract(), program.modelVertex().usage(), program.fragment().usage(),
                    deviceLimits(), UniformLayout.OPTIMIZED_SUBSET);
            require(models.requiredUniforms().equals(bindings.requiredUniforms()) && models.descriptors().equals(bindings.descriptors()),
                    "The shadow program needs other inputs for models than for terrain");
        }
        colors = program.contract().outputs().size();
        NativeGraphicsBindings.validateColorAttachmentCount(bindings, colors);
        common = resources(program, bindings);
        pipeline = EarlyPipeline.graphics("shadow", device, bindings, (graphics, layout) -> GraphicsPipelines.createShadowRasterPipeline(device, graphics, program,
                program.vertex(), layout, ResidentTerrainLayout.STRIDE, ResidentTerrain.attributes(program.vertex()), size));
        modelPipeline = EarlyPipeline.graphics("shadow models", device, bindings, (graphics, layout) -> GraphicsPipelines.createShadowRasterPipeline(device, graphics, program,
                program.modelVertex(), layout, FeatureGeometry.STRIDE, FeatureGeometry.attributes(program.modelVertex()), size));
        preparesModels = !program.models().none();
        gameLayout = preparesModels ? GameModelVertices.layout(Pipelines.ENTITY_CUTOUT, program.modelVertex()) : null;
        if (gameLayout != null) gamePipeline = EarlyPipeline.graphics("shadow models of the game", device, bindings, (graphics, layout) -> GraphicsPipelines.createShadowRasterPipeline(device,
                graphics, program, program.modelVertex(), layout, gameLayout.stride(), gameLayout.attributes(), size));
    }

    /** Starts to make what the first frame draws with. */
    void prepare() {
        if (pipeline == null) return;
        pipeline.prepare();
        if (preparesModels) modelPipeline.prepare();
        if (gamePipeline != null) gamePipeline.prepare();
    }

    /** Whether the first frame would not wait for the driver. */
    boolean ready() { return pipeline == null || pipeline.settled() && (!preparesModels || modelPipeline.settled()) && (gamePipeline == null || gamePipeline.settled()); }

    /** Null when the pack declares no custom images. */
    PackStorageResources storage() { return storage; }
    PackShadowTargets targets() { return targets; }
    /** What the programs of the whole frame share. */
    NativePackResources fixed() { return fixed; }
    Map<String, NativeGraphicsDescriptors.Resource> sharedSceneTextures() {
        return Map.of("tex", common.get("tex"), "noisetex", fixed.noise());
    }

    Map<String, Object> reflectedStorageWriters() {
        var writers = new LinkedHashMap<String, Object>();
        if (bindings != null) for (var descriptor : bindings.descriptors()) {
            if (descriptor.writableStages().isEmpty()) continue;
            var resource = common.get(descriptor.name());
            long handle = switch (resource) {
                case NativeGraphicsDescriptors.BufferResource buffer -> buffer.buffer();
                case NativeGraphicsDescriptors.ImageResource image -> ((NativeStorageImages.Image) image.lifetimeAnchor()).imageHandle();
                default -> throw new IllegalStateException("Missing shadow storage writer " + descriptor.name());
            };
            writers.put(descriptor.name(), Map.of("handle", Long.toUnsignedString(handle, 16),
                    "binding", descriptor.binding(), "stages", descriptor.writableStages()));
        }
        return Map.copyOf(writers);
    }

    record AtlasSampler(int minFilter, int magFilter, int mipMode, int wrap, int minLod, int maxLod,
                        int baseLevel, int levelCount) {}
    private AtlasSampler atlasSampler;
    AtlasSampler atlasSampler() { return atlasSampler; }

    void clearStorageForFrame() {
        if (storage == null) return;
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        storage.recordFrameClear(commands);
        storage.append(commands);
    }

    void recordRasterFrame(PackShadowRasterProgram.Compiled program, Map<Layer, byte[]> terrain,
                           Map<Layer, Map<String, UniformBlockWriter.Value>> uniformValues, boolean reverseTranslucent) {
        recordRasterFrame(null, program, terrain, null, uniformValues, reverseTranslucent, List.of(), null);
    }

    void recordResidentFrame(FrameMemory memory, PackShadowRasterProgram.Compiled program, ResidentTerrain.Frame terrain,
                             Map<Layer, Map<String, UniformBlockWriter.Value>> uniformValues) {
        recordRasterFrame(memory, program, null, terrain, uniformValues, false, List.of(), null);
    }

    Map<String, Object> recordResidentFrameWithModels(FrameMemory memory, PackShadowRasterProgram.Compiled program, ResidentTerrain.Frame terrain,
            Map<Layer, Map<String, UniformBlockWriter.Value>> uniformValues, MinecraftFrameInputs.Snapshot frame,
            List<CompiledSectionMesh> blockEntities, NativeOverworldTargets outputs, boolean capture) {
        return recordRasterFrame(memory, program, null, terrain, uniformValues, false, List.of(), new Models(frame, blockEntities, outputs, capture));
    }

    /** Draws either {@code terrain} (expanded, camera-relative vertices) or {@code resident} with {@code memory}; the program must match. */
    private Map<String, Object> recordRasterFrame(FrameMemory memory, PackShadowRasterProgram.Compiled program, Map<Layer, byte[]> terrain, ResidentTerrain.Frame resident,
            Map<Layer, Map<String, UniformBlockWriter.Value>> uniformValues, boolean reverseTranslucent,
            List<TraceRange> trace, Models models) {
        require((resident != null || !terrain.isEmpty()) && bindings != null && !closed && fence == null, "Shadow raster is not ready for a frame");
        residentFrame = resident;
        int buffersBefore = buffers.size();
        var batches = new EnumMap<Layer, Batch>(Layer.class);
        for (var layer : Layer.values()) {
            var bytes = resident == null ? terrain.get(layer) : null;
            if (resident == null && (bytes == null || bytes.length == 0)) continue;
            var writer = new UniformBlockWriter(bindings.requiredUniforms());
            var values = uniformValues.get(layer);
            for (var member : bindings.requiredUniforms().members()) {
                var value = values.get(member.name());
                require(value != null, "Missing live shadow input " + member.name());
                writer.set(member.name(), value);
            }
            var scope = new LinkedHashMap<>(common);
            DescriptorBinding set;
            if (memory != null) {
                scope.put(bindings.requiredUniforms().name(), memory.uniform(writer.copyBytes()).uniform());
                set = memory.descriptors(bindings, scope);
            } else {
                var buffer = upload("uniforms " + layer, GpuBuffer.USAGE_UNIFORM, writer.copyBytes());
                scope.put(bindings.requiredUniforms().name(), new NativeGraphicsDescriptors.BufferResource(device, buffer.vkBuffer(),
                        buffer.size(), 0, buffer.size(), 1, buffer));
                var owned = NativeGraphicsDescriptors.create(backend, encoder, bindings, scope);
                descriptors.add(owned);
                set = owned;
            }
            if (resident != null) {
                var sections = resident.shadow(layer);
                batches.put(layer, new Batch(null, null, set, sections.indexCount(), sections, null));
                continue;
            }
            byte[] indices = quadIndices(bytes.length, reverseTranslucent && layer == Layer.TRANSLUCENT);
            batches.put(layer, new Batch(new Range(upload("terrain " + layer, GpuBuffer.USAGE_VERTEX, bytes)),
                    new Range(upload("quad indices " + layer, GpuBuffer.USAGE_INDEX, indices)), set, indices.length / Integer.BYTES));
        }
        require(!batches.isEmpty(), "No prepared terrain caster draws");
        if (resident == null && expandedPipeline.pipeline == 0)
            GraphicsPipelines.createShadowRasterPipeline(device, expandedPipeline, program, program.vertex(),
                    batches.values().iterator().next().set().layout(), STRIDE, attributes(program), size);
        targets.clearForFrame();
        recordPass(batches.entrySet().stream().filter(entry -> entry.getKey() != Layer.TRANSLUCENT).map(Map.Entry::getValue).toList(), 0, -1);
        long start = System.nanoTime();
        var modelReceipt = models == null ? Map.<String, Object>of()
                : recordModels(memory, program, uniformValues.get(Layer.SOLID), models);
        dev.unifiedrenderer.profiling.FrameTimeline.since(start, "cpu part: shadow models");
        targets.copyOpaqueDepth();
        if (batches.containsKey(Layer.TRANSLUCENT)) {
            var translucent = batches.get(Layer.TRANSLUCENT);
            if (trace.isEmpty()) recordPass(List.of(translucent), 0, -1);
            else {
                require(!reverseTranslucent, "Traced ranges refer to the original draw order");
                recordTranslucentTrace(translucent, trace);
            }
        }
        descriptors.forEach(NativeGraphicsDescriptors::retire);
        descriptors.clear();
        buffers.subList(buffersBefore, buffers.size()).forEach(GpuBuffer::close);
        buffers.subList(buffersBefore, buffers.size()).clear();
        residentFrame = null;
        return modelReceipt;
    }

    private Map<String, Object> recordModels(FrameMemory memory, PackShadowRasterProgram.Compiled program,
            Map<String, UniformBlockWriter.Value> uniforms, Models models) {
        var routes = program.models();
        if (routes.none()) return Map.of("status", "NOT RUN", "policy", routes, "draws", List.of());
        if (modelCasters == null) modelCasters = new GameShadowModelCasters(Minecraft.getInstance());
        var shadowView = matrix(uniforms.get("shadowModelView"));
        var projection = matrix(uniforms.get("shadowProjection"));
        var selected = modelCasters.capture(models.frame(), shadowView, projection, routes, models.terrain());
        var sources = selected.draws();
        if (sources.isEmpty()) return Map.of("status", "NOT RUN", "policy", routes, "draws", List.of(),
                "selection", "LIGHT_SPACE");
        if (models.capture()) captureModelBoundary(models.targets(), "caster-terrain-before");
        var macros = SceneInputSession.current().orElseThrow().environmentMacros();
        int phase = Integer.parseInt(macros.get("MC_RENDER_STAGE_ENTITIES"));
        int blockPhase = Integer.parseInt(macros.get("MC_RENDER_STAGE_BLOCK_ENTITIES"));
        int neutralPhase = Integer.parseInt(macros.get("MC_RENDER_STAGE_NONE"));
        var draws = new ArrayList<Map<String, Object>>();
        var groups = new ArrayList<Map<String, Object>>();
        boolean observed = models.targets().observer.enabled(), game = GameModelVertices.active();
        var instances = new ArrayList<Batch>();
        for (int first = 0; first < sources.size();) {
            var source = sources.get(first);
            var texture = diffuse(source);
            var view = (VulkanGpuTextureView) texture.lifetimeAnchor();
            int end = first + 1;
            while (end < sources.size() && sources.get(end).entity() == source.entity()
                    && diffuse(sources.get(end)).equals(texture)) end++;
            String route = source.entity() ? "shadow_entities" : "shadow_block";
            String resolved = source.entity() ? routes.entityProgram() : routes.blockProgram();
            require(program.vertex().resource().equals(resolved + ".vsh") && program.fragment().resource().equals(resolved + ".fsh"),
                    "Model shadow route needs a separate shader pair: " + route + " -> " + resolved);
            // Iris runs the translucent-type player body after the solid batch, in the NONE stage.
            // Translucent entity features run in the same translucent loop (iris-translucent-entities-r3).
            String shadowPipeline = Pipelines.of(source.type()).getLocation().toString();
            boolean translucentBody = shadowPipeline.equals("minecraft:pipeline/entity_translucent")
                    || shadowPipeline.equals("minecraft:pipeline/item_translucent");
            int renderStage = source.entity() ? translucentBody ? neutralPhase : phase : blockPhase;
            for (int index = first, next; index < end; index = next) {
                var draw = sources.get(index);
                next = index + 1;
                if (!observed && game) while (next < end && draw.joins(sources.get(next))) next++;
                var item = draw.item();
                // Iris's entity id does not reach the lightning's custom geometry in the shadow batch, so the pack's
                // "remove lightning shadows" discard (entityId 50004) never fires there and the bolt casts (iris-det-m3).
                boolean entityContext = draw.entity()
                        && Pipelines.of(draw.type()) != Pipelines.LIGHTNING;
                int entityId = entityContext ? Short.toUnsignedInt((short) draw.owner().selectedId()) : 0;
                // A held item keeps its holder's entity id and carries Iris's rendered-item block-entity flag and id.
                int blockId = draw.blockEntityId();
                int renderedItemId = item == null ? 0 : item.renderedItemId();
                var modelView = new Matrix4f().set(toArray(draw.transform().modelView()));
                float time = ((UniformBlockWriter.FloatValue) uniforms.get("frameTimeCounter")).components()[0];
                byte[] vertexBytes = observed ? withIds(FeatureGeometry.convert(draw, FeatureGeometry.STRIDE, false, time), entityId, blockId, renderedItemId) : null;
                var values = new LinkedHashMap<>(uniforms);
                values.put("urTranslator_modelView", UniformBlockWriter.floats(modelView.get(new float[16])));
                values.put("urTranslator_modelViewProjection", UniformBlockWriter.floats(new Matrix4f(projection).mul(modelView).get(new float[16])));
                values.put("urTranslator_normalMatrix", UniformBlockWriter.floats(modelView.normal(new Matrix3f()).get(new float[9])));
                values.put("urTranslator_textureMatrix0", UniformBlockWriter.floats(toArray(draw.transform().textureMatrix())));
                values.put("entityId", UniformBlockWriter.ints(entityId));
                values.put("blockEntityId", UniformBlockWriter.ints(blockId));
                values.put("currentRenderedItemId", UniformBlockWriter.ints(renderedItemId));
                values.put("renderStage", UniformBlockWriter.ints(renderStage));
                var atlasSize = draw.atlas() ? UniformBlockWriter.ints(view.getWidth(0), view.getHeight(0)) : UniformBlockWriter.ints(0, 0);
                values.put("atlasSize", atlasSize);
                values.put(dev.unifiedrenderer.compiler.LegacyShaderTranslator.SHADOW_ALPHA_REFERENCE, UniformBlockWriter.floats(0.1f));
                var writer = new UniformBlockWriter(bindings.requiredUniforms());
                for (var member : bindings.requiredUniforms().members()) {
                    var value = values.get(member.name());
                    require(value != null, "Missing live model shadow uniform " + member.name());
                    writer.set(member.name(), value);
                }
                var scope = new LinkedHashMap<>(common);
                scope.put("tex", texture);
                scope.put(bindings.requiredUniforms().name(), memory.uniform(writer.copyBytes()).uniform());
                var set = memory.descriptors(bindings, scope);
                var ids = new FeatureGeometry.Ids(entityId, blockId, renderedItemId);
                // The layout is that of all solid models.
                if (!observed && game && gameLayout != null && draw.route().shape() == dev.unifiedrenderer.integration.scene.FeatureRoutes.Shape.MODEL
                        && Pipelines.of(draw.type()).getVertexFormatBinding(0).equals(com.mojang.blaze3d.vertex.DefaultVertexFormat.ENTITY)) {
                    var model = GameModelVertices.place(memory, sources.subList(index, next), gameLayout, false, ids);
                    instances.add(new Batch(null, new Range(modelIndices.holding(model.indices())), set, model.indices(), null, model));
                    continue;
                }
                var vertex = observed ? memory.geometry(route + " vertices", vertexBytes, models.capture())
                        : FeatureGeometry.write(memory, sources.subList(index, next), FeatureGeometry.STRIDE, false, time, ids);
                int indices = Math.toIntExact(vertex.size() / FeatureGeometry.STRIDE / 4 * 6);
                instances.add(new Batch(new Range(vertex), new Range(modelIndices.holding(indices)), set, indices));
                if (models.capture()) models.targets().captureOpaqueVertexBuffer(vertex.buffer(), "caster-model-vertices-" + index);
                if (observed) draws.add(Map.ofEntries(Map.entry("owner", draw.owner()), Map.entry("casterKey", draw.casterKey()),
                        Map.entry("indices", indices),
                        Map.entry("vertexBuffer", Long.toUnsignedString(vertex.handle(), 16)),
                        Map.entry("vertexSha256", PackPrepareProgram.hash(vertexBytes)),
                        Map.entry("modelView", modelView.get(new float[16])),
                        Map.entry("entityId", entityId), Map.entry("blockEntityId", blockId),
                        Map.entry("currentRenderedItemId", renderedItemId),
                        Map.entry("pipeline", Pipelines.of(draw.type()).getLocation().toString()),
                        Map.entry("renderStage", renderStage),
                        Map.entry("sourceVertexOffset", draw.stageVertexOffset()), Map.entry("atlasSize", atlasSize.components()),
                        Map.entry("preparedGroup", draw.preparedGroup())));
            }
            if (!observed) {
                if (!source.entity()) phase = neutralPhase;
                first = end;
                continue;
            }
            recordPass(instances, 0, -1, modelPipeline.get());
            instances.clear();
            var image = (com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture) view.texture();
            String boundary = "caster-group-" + groups.size();
            if (models.capture()) captureModelBoundary(models.targets(), boundary);
            groups.add(Map.ofEntries(Map.entry("path", route), Map.entry("program", resolved),
                    Map.entry("firstDraw", first), Map.entry("drawCount", end - first), Map.entry("boundary", boundary),
                    Map.entry("renderStage", renderStage), Map.entry("texture", image.getLabel()),
                    Map.entry("image", NativeOverworldFullscreen.id(image)), Map.entry("view", Long.toUnsignedString(texture.view(), 16)),
                    Map.entry("sampler", Long.toUnsignedString(texture.sampler(), 16)),
                    Map.entry("extent", List.of(view.getWidth(0), view.getHeight(0))), Map.entry("alphaReference", 0.1f),
                    Map.entry("depthCompare", "LESS_OR_EQUAL"), Map.entry("cull", "NONE"), Map.entry("depthWrite", true),
                    Map.entry("blend", false), Map.entry("provokingVertex", "OPENGL_LAST_EQUIVALENT")));
            if (!source.entity()) phase = neutralPhase;
            first = end;
        }
        if (!observed) {
            recordPass(instances, 0, -1, modelPipeline.get());
            return Map.of("status", "LIVE");
        }
        var images = new LinkedHashMap<String, String>();
        for (String name : ATTACHMENTS) images.put(name, NativeOverworldFullscreen.id(
                (com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture) targets.texture(name, 0)));
        return Map.ofEntries(Map.entry("status", "LIVE"), Map.entry("policy", routes), Map.entry("draws", draws),
                Map.entry("groups", groups), Map.entry("targets", images), Map.entry("projection", uniforms.get("shadowProjection")),
                Map.entry("shadowView", uniforms.get("shadowModelView")), Map.entry("clock", uniforms.get("frameTimeCounter")),
                Map.entry("phase", "BEFORE_OPAQUE_SHADOW_DEPTH_COPY"), Map.entry("selection", "LIGHT_SPACE"));
    }

    private void captureModelBoundary(NativeOverworldTargets outputs, String label) {
        for (String name : TRACE_ATTACHMENTS) outputs.captureHistory(
                (com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture) targets.texture(name, 0), 0, label + "-" + name);
    }

    /** Untextured features (lightning) sample opaque white, as Iris binds it. */
    private NativeGraphicsDescriptors.ImageResource diffuse(dev.unifiedrenderer.integration.scene.GameFeatureInputs.FeatureDraw source) {
        var texture = source.texture("Sampler0");
        if (texture != null) return NativeFeatureDraws.texture(device, texture);
        if (untexturedWhite == null) {
            untexturedWhite = NativeFeatureDraws.createUntexturedWhite();
            untexturedWhiteView = (VulkanGpuTextureView) RenderSystem.getDevice().createTextureView(untexturedWhite);
        }
        return NativeFeatureDraws.untexturedWhite(device, untexturedWhiteView);
    }

    private static byte[] withIds(byte[] vertices, int entityId, int blockId, int renderedItemId) {
        var data = ByteBuffer.wrap(vertices).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < data.limit(); i += FeatureGeometry.STRIDE)
            data.putFloat(i + 76, entityId).putFloat(i + 80, blockId).putFloat(i + 84, renderedItemId);
        return vertices;
    }

    private static float[] toArray(List<Float> value) {
        var words = new float[value.size()];
        for (int i = 0; i < words.length; i++) words[i] = value.get(i);
        return words;
    }

    private static Matrix4f matrix(UniformBlockWriter.Value uniform) {
        return new Matrix4f().set(((UniformBlockWriter.FloatValue) uniform).components());
    }

    private void recordTranslucentTrace(Batch batch, List<TraceRange> trace) {
        captureTraceWindow("opaque", "", 0, 0);
        int next = 0;
        for (var range : trace) {
            require(range.firstIndex() >= next && range.count() > 0
                    && range.firstIndex() + range.count() <= batch.indexCount(), "Invalid translucent trace range");
            if (range.firstIndex() > next)
                recordPass(List.of(batch), next, range.firstIndex() - next);
            recordPass(List.of(batch), range.firstIndex(), range.count());
            captureTraceWindow("translucent", range.section(), range.firstIndex(), range.count());
            next = range.firstIndex() + range.count();
        }
        if (next < batch.indexCount()) recordPass(List.of(batch), next, batch.indexCount() - next);
        captureTraceWindow("combined", "", 0, batch.indexCount());
    }

    private void captureTraceWindow(String phase, String section, int firstIndex, int count) {
        int extent = ShadowRasterSectionRoster.TRACE_SIZE;
        int bytes = extent * extent * 4;
        var read = (VulkanGpuBuffer) frontend.createBuffer(() -> "shadow trace " + phase,
                GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, (long) bytes * TRACE_ATTACHMENTS.size());
        traceWindows.add(new TraceWindow(phase, section, firstIndex, count, read));
        for (int i = 0; i < TRACE_ATTACHMENTS.size(); i++)
            Gpu.copy(frontend.createCommandEncoder(), targets.texture(TRACE_ATTACHMENTS.get(i), 0), read,
                    (long) bytes * i, () -> {}, 0, ShadowRasterSectionRoster.TRACE_LEFT,
                    ShadowRasterSectionRoster.TRACE_BOTTOM, extent, extent);
    }

    List<Map<String, Object>> writeTrace(Path root, String prefix) throws IOException {
        require(complete(), "Shadow diagnostic readback requires its completed fence");
        var frames = new ArrayList<Map<String, Object>>();
        int extent = ShadowRasterSectionRoster.TRACE_SIZE;
        for (var window : traceWindows) {
            var attachments = new LinkedHashMap<String, Object>();
            try (var mapping = window.bytes().map(true, false)) {
                for (int i = 0; i < TRACE_ATTACHMENTS.size(); i++) {
                    String name = TRACE_ATTACHMENTS.get(i);
                    byte[] bytes = new byte[extent * extent * 4];
                    mapping.data().get(i * bytes.length, bytes);
                    String file = prefix + frames.size() + "-" + name + ".bin";
                    java.nio.file.Files.write(root.resolve(file), bytes, java.nio.file.StandardOpenOption.CREATE_NEW);
                    attachments.put(name, Map.of("file", file,
                            "sha256", dev.unifiedrenderer.shader.runtime.PackPrepareProgram.hash(bytes)));
                }
            }
            frames.add(Map.of("phase", window.phase(), "section", window.section(), "firstIndex", window.firstIndex(),
                    "indexCount", window.count(), "attachments", attachments));
        }
        return List.copyOf(frames);
    }

    void captureAttachments() {
        int imageBytes = Math.multiplyExact(Math.multiplyExact(size, size), 4);
        readback = buffer("attachment readback", GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, imageBytes * ATTACHMENTS.size());
        for (int i = 0; i < ATTACHMENTS.size(); i++)
            Gpu.copy(frontend.createCommandEncoder(), targets.texture(ATTACHMENTS.get(i), 0), readback, (long) imageBytes * i, () -> {}, 0);
        fence = frontend.createCommandEncoder().createFence();
    }

    private Map<String, NativeGraphicsDescriptors.Resource> resources(PackShadowRasterProgram.Compiled program, NativeGraphicsBindings.Plan bindings) {
        var resources = new LinkedHashMap<String, NativeGraphicsDescriptors.Resource>();
        var names = bindings.descriptors().stream().map(NativeGraphicsBindings.Descriptor::name).collect(java.util.stream.Collectors.toSet());
        for (var descriptor : bindings.descriptors()) {
            String name = descriptor.name();
            switch (descriptor.kind()) {
                case UNIFORM_BUFFER -> { }
                case STORAGE_IMAGE, STORAGE_BUFFER -> resources.put(name, fixed.storage(descriptor, program.contract()));
                case COMBINED_IMAGE_SAMPLER -> {
                    if (name.equals("tex")) {
                        var atlas = (VulkanGpuTextureView) Textures.view(Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS));
                        atlasSampler = new AtlasSampler(VK_FILTER_NEAREST, VK_FILTER_NEAREST, VK_SAMPLER_MIPMAP_MODE_LINEAR,
                                VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE, 0, atlas.texture().getMipLevels() - 1,
                                atlas.baseMipLevel(), atlas.mipLevels());
                        resources.put(name, sampled(atlas, sampler(atlasSampler.minFilter(), atlasSampler.mipMode(),
                                atlasSampler.wrap(), atlasSampler.maxLod())));
                    } else resources.put(name, fixed.sampled(PackInputRules.source(name, names, PackInputRules.Group.GBUFFERS,
                            fixed.textures(), fixed.storageSamplers()).orElseThrow(() -> new IllegalStateException("Unknown shadow sampler " + name)), descriptor));
                }
            }
        }
        return resources;
    }

    private NativeGraphicsDescriptors.ImageResource sampled(VulkanGpuTextureView view, long sampler) {
        var metadata = new NativeGraphicsBindings.ImageMetadata(NativeGraphicsBindings.Dimension.D2, NativeGraphicsBindings.Scalar.FLOAT,
                "rgba8", false, false, view.getWidth(0), view.getHeight(0), 1, 1, 1);
        require(view.texture().getFormat() == GpuFormat.RGBA8_UNORM, "Expected the measured RGBA8 pack texture");
        return new NativeGraphicsDescriptors.ImageResource(device, view.vkImageView(), sampler, VK_IMAGE_LAYOUT_GENERAL, metadata, view);
    }

    private void recordPass(List<Batch> draws, int firstIndex, int indexCount) {
        recordPass(draws, firstIndex, indexCount, residentFrame == null ? expandedPipeline : pipeline.get());
    }

    private void recordPass(List<Batch> draws, int firstIndex, int indexCount, GraphicsPipelines.Graphics graphics) {
        if (draws.isEmpty()) return;
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            var color = VkRenderingAttachmentInfoKHR.calloc(colors, stack);
            for (int i = 0; i < colors; i++) attachment(color.get(i), "shadowcolor" + i);
            var depth = VkRenderingAttachmentInfoKHR.calloc(stack);
            attachment(depth, ALL_DEPTH);
            var rendering = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1).pColorAttachments(color).pDepthAttachment(depth);
            rendering.renderArea().extent().set(size, size);
            vkCmdBeginRenderingKHR(commands, rendering);
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, graphics.pipeline);
            var offset = stack.mallocLong(1);
            var vertices = stack.mallocLong(1);
            // Models run the same shader without the unpacking; instance 0 is the identity row.
            if (residentFrame != null) residentFrame.bindRows(commands, stack);
            var bound = graphics;
            for (var batch : draws) {
                var needed = batch.model() == null ? graphics : gamePipeline.get();
                if (needed != bound) {
                    bound = needed;
                    vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, bound.pipeline);
                }
                batch.set().bind(commands, bound.layout);
                if (batch.sections() != null) {
                    residentFrame.draw(commands, stack, batch.sections());
                    continue;
                }
                if (batch.model() != null) batch.model().bind(commands, stack);
                else vkCmdBindVertexBuffers(commands, 0, vertices.put(0, batch.vertices().buffer()), offset.put(0, batch.vertices().offset()));
                vkCmdBindIndexBuffer(commands, batch.indices().buffer(), batch.indices().offset(), VK_INDEX_TYPE_UINT32);
                vkCmdDrawIndexed(commands, indexCount < 0 ? batch.indexCount() : indexCount, 1, firstIndex, 0, 0);
            }
            vkCmdEndRenderingKHR(commands);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            require(vkEndCommandBuffer(commands) == VK_SUCCESS, "Unable to complete Overworld shadow raster recording");
            encoder.execute(commands);
        }
    }

    private void attachment(VkRenderingAttachmentInfo info, String name) {
        info.sType$Default().imageView(((VulkanGpuTextureView) targets.view(name, 0)).vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE);
    }

    boolean complete() { return fence != null && fence.awaitCompletion(0); }

    static byte[] quadIndices(int vertexBytes, boolean reverseQuads) {
        return quadIndices(vertexBytes, reverseQuads, STRIDE);
    }

    static byte[] quadIndices(int vertexBytes, boolean reverseQuads, int stride) {
        require(vertexBytes > 0 && vertexBytes % (stride * 4) == 0, "Actual terrain batch contains a partial quad");
        int quads = vertexBytes / (stride * 4);
        var indices = ByteBuffer.allocate(Math.multiplyExact(quads, 6 * Integer.BYTES)).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < quads; i++) {
            int quad = reverseQuads ? quads - i - 1 : i;
            QuadIndices.write(quad, indices::putInt);
        }
        return indices.array();
    }

    Map<String, byte[]> readAttachments() {
        require(complete(), "Shadow raster readback requires its completed game fence");
        int imageBytes = size * size * 4;
        var result = new LinkedHashMap<String, byte[]>();
        try (var mapping = readback.map(true, false)) {
            var data = mapping.data();
            for (int i = 0; i < ATTACHMENTS.size(); i++) {
                var bytes = new byte[imageBytes];
                data.get(i * imageBytes, bytes);
                result.put(ATTACHMENTS.get(i), bytes);
            }
        }
        return result;
    }

    private static List<GraphicsPipelines.Attribute> attributes(PackShadowRasterProgram.Compiled program) {
        return attributes(program.vertex(), false);
    }

    static List<GraphicsPipelines.Attribute> attributes(PackPrepareProgram.Stage vertex, boolean scene) {
        var names = new ArrayList<>(List.of("urTranslator_vertex", "urTranslator_texCoord0", "urTranslator_texCoord1", "urTranslator_color",
                "urTranslator_normal", "mc_Entity", "mc_midTexCoord", "at_midBlock"));
        if (scene) names.addAll(List.of("at_tangent", "mc_chunkFade"));
        var result = new ArrayList<GraphicsPipelines.Attribute>();
        for (var resource : vertex.usage().active()) {
            var item = resource.declaration();
            if (item.kind() != SpirvReflection.Kind.INPUT) continue;
            int i = names.indexOf(item.name()), components = i == 4 ? 3 : i == 9 ? 1 : 4;
            require(i >= 0 && item.location() != null && item.type().vectorSize() == components && item.type().bitWidth() == 32,
                    "Unrecognized shadow vertex input " + item.name());
            int format = switch (components) {
                case 1 -> VK_FORMAT_R32_SFLOAT;
                case 3 -> VK_FORMAT_R32G32B32_SFLOAT;
                default -> VK_FORMAT_R32G32B32A32_SFLOAT;
            };
            result.add(new GraphicsPipelines.Attribute(item.location(), format,
                    (i * 4 - (i > 4 ? 1 : 0)) * Float.BYTES));
        }
        require(result.size() == names.size(), "The selected pack changed its terrain vertex ABI");
        return result;
    }

    NativeGraphicsBindings.Limits deviceLimits() {
        try (var stack = MemoryStack.stackPush()) {
            var properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), properties);
            var l = properties.limits();
            require(size <= l.maxFramebufferWidth() && size <= l.maxFramebufferHeight()
                    && size <= l.maxViewportDimensions(0) && size <= l.maxViewportDimensions(1), "Unsupported shadow target size on game device");
            return NativeGraphicsBindings.Limits.fromDevice(l);
        }
    }

    private long sampler(int filter, int mipMode, int wrap, int maxLod) {
        try (var stack = MemoryStack.stackPush()) {
            var info = VkSamplerCreateInfo.calloc(stack).sType$Default().minFilter(filter).magFilter(filter).mipmapMode(mipMode)
                    .addressModeU(wrap).addressModeV(wrap).addressModeW(wrap).maxLod(maxLod);
            var out = stack.mallocLong(1);
            require(vkCreateSampler(device, info, null, out) == VK_SUCCESS, "Unable to create the measured shadow sampler");
            samplers.add(out.get(0));
            return out.get(0);
        }
    }

    private VulkanGpuBuffer upload(String name, int flags, byte[] bytes) {
        var result = buffer(name, flags | GpuBuffer.USAGE_MAP_WRITE, bytes.length);
        try (var mapping = result.map(false, true)) { mapping.data().put(bytes); }
        return result;
    }

    private VulkanGpuBuffer buffer(String name, int flags, int bytes) {
        var result = frontend.createBuffer(() -> "Unified shadow " + name, flags, bytes);
        buffers.add(result);
        return (VulkanGpuBuffer) result;
    }

    @Override public void close() throws Exception {
        if (closed) return;
        closed = true;
        if (modelCasters != null) modelCasters.close();
        modelIndices.close();
        if (untexturedWhiteView != null) untexturedWhiteView.close();
        if (untexturedWhite != null) untexturedWhite.close();
        if (fence != null) fence.close();
        traceWindows.forEach(window -> window.bytes().close());
        encoder.queueForDestroy(this);
        descriptors.forEach(NativeGraphicsDescriptors::retire);
        if (fixed != null) fixed.close();
        if (storage != null) storage.retire();
        if (targets != null) targets.close();
        buffers.forEach(GpuBuffer::close);
    }

    @Override public void destroy() {
        if (pipeline != null) pipeline.destroy();
        if (modelPipeline != null) modelPipeline.destroy();
        if (gamePipeline != null) gamePipeline.destroy();
        expandedPipeline.destroy(device);
        if (fixed != null) fixed.destroy();
        for (long sampler : samplers) vkDestroySampler(device, sampler, null);
        destroyed = true;
    }

    private boolean destroyed;
    boolean destroyed() { return destroyed && (storage == null || storage.destructionCompleted()); }

    static void vec4(ByteBuffer data, float x, float y, float z, float w) {
        data.putFloat(x).putFloat(y).putFloat(z).putFloat(w);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
