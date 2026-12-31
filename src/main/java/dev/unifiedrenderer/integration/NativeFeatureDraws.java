package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Pipelines;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.scene.FeatureRoutes;
import dev.unifiedrenderer.integration.scene.FeatureState;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.integration.scene.RouteCounters;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.FeatureProgram;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Group;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import net.minecraft.client.Minecraft;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkImageViewCreateInfo;
import org.lwjgl.vulkan.VkRenderingAttachmentInfo;
import org.lwjgl.vulkan.VkRenderingAttachmentInfoKHR;
import org.lwjgl.vulkan.VkRenderingInfoKHR;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.vulkan.KHRDynamicRendering.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Draws submitted models, items, blocks and text with the pack program their route names. One pipeline exists for each
 * vanilla pipeline and program that has been seen together. All calls belong to the render thread.
 */
final class NativeFeatureDraws implements AutoCloseable, Destroyable {
    /** One pack program, ready for any vanilla pipeline. */
    record Program(FeatureProgram id, PackTerrainSceneProgram.Compiled compiled, NativeGraphicsBindings.Plan bindings,
                   List<GraphicsPipelines.Attribute> attributes, int stride) {
        List<Integer> targets() { return compiled.targets(); }
        /** Whether draws write a custom image or buffer. */
        boolean stores() { return bindings.descriptors().stream().anyMatch(binding -> !binding.writableStages().isEmpty()); }
    }

    /** A program at its place in the frame. */
    private record Placed(List<VulkanGpuTextureView> attachments, NativePackInputs.Bound inputs, VulkanGpuTextureView depth) {}

    static final class Pipeline {
        final String name;
        final FeatureState state;
        final GraphicsPipelines.Graphics graphics;
        /** Null when its vertices come from {@link FeatureGeometry}. */
        final GameModelVertices.Layout layout;
        Pipeline(String name, FeatureState state, GameModelVertices.Layout layout, GraphicsPipelines.Graphics graphics) {
            this.name = name;
            this.state = state;
            this.layout = layout;
            this.graphics = graphics;
        }
    }

    /**
     * What all draws of one pass share.
     *
     * @param shake what the view contains besides the matrices of the submissions, or null
     */
    record Pass(FrameMemory memory, OverworldFrameSchedule.Stage stage, Matrix4f projection, Matrix4f shake,
                Map<String, UniformBlockWriter.Value> live) {}

    /** What a capture records about a draw. */
    private final QuadIndices quadIndices = new QuadIndices();

    record Drawn(Program program, Pipeline pipeline, Map<String, UniformBlockWriter.Value> uniforms, byte[] uniformBytes, byte[] vertices,
                 FrameMemory.Slice vertex, int indexCount, Map<String, NativeGraphicsDescriptors.Resource> resources) {
        int vertexCount() { return vertices.length / program.stride(); }
    }

    /** @param vertex of {@link FeatureGeometry}, or null for {@code model} */
    private record Command(GraphicsPipelines.Graphics graphics, DescriptorBinding set, FrameMemory.Slice vertex, GameModelVertices.Placed model, int count, boolean lines) {}

    private record Indices(long buffer, int type) {
        /** Of the game. */
        static Indices lines(int count) {
            var sequence = RenderSystem.getSequentialBuffer(PrimitiveTopology.LINES);
            long buffer = ((VulkanGpuBuffer) sequence.getBuffer(count)).vkBuffer();
            return new Indices(buffer, sequence.type().bytes == 2 ? VK_INDEX_TYPE_UINT16 : VK_INDEX_TYPE_UINT32);
        }
    }

    private static final Map<RenderPipeline, String> NAMES = new IdentityHashMap<>(Map.of(
            Pipelines.BEACON_BEAM_OPAQUE, "beacon-core", Pipelines.BEACON_BEAM_TRANSLUCENT, "beacon-glow",
            Pipelines.EYES, "emissive-eyes", Pipelines.ENTITY_TRANSLUCENT, "translucent-entity",
            Pipelines.ITEM_TRANSLUCENT, "translucent-item", Pipelines.TEXT_POLYGON_OFFSET, "text-block"));

    private final com.mojang.renderpearl.backend.vulkan.VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final Map<FeatureProgram, Program> programs = new EnumMap<>(FeatureProgram.class);
    private final Map<RenderPipeline, Map<FeatureProgram, Pipeline>> pipelines = new IdentityHashMap<>();
    private record Variant(FeatureProgram program, FeatureState state, GameModelVertices.Layout layout) {}
    private final EarlyPipelines<Variant> graphics;
    private final Set<String> modules = new HashSet<>();
    /** Views that read the red channel of a glyph page as white with that alpha, by the game's own view. */
    private final Map<VulkanGpuTextureView, Long> glyphPages = new IdentityHashMap<>();
    private final FrameObserver observer;
    private final ArrayList<Command> batch = new ArrayList<>();
    private final NativeOverworldTargets targets;
    private final NativePackInputs shared;
    private final Map<OverworldFrameSchedule.Stage, Map<FeatureProgram, Placed>> placed = new IdentityHashMap<>();
    /** Null unless the mask of the water is a picture of its own. */
    private Placed waterMask;
    private Placed batched;
    private VulkanGpuTexture white;
    private VulkanGpuTextureView whiteView;
    private boolean closed, retired, game = GameModelVertices.active();

    NativeFeatureDraws(Map<FeatureProgram, PackTerrainSceneProgram.Compiled> features, NativeOverworldTargets targets, NativePackInputs shared,
                       NativeGraphicsBindings.Limits limits, FrameObserver observer) {
        this.observer = observer;
        this.targets = targets;
        this.shared = shared;
        features.forEach((id, program) -> {
            var bindings = NativeGraphicsBindings.compile(program.contract(), program.vertex().usage(), program.fragment().usage(),
                    limits, UniformLayout.OPTIMIZED_SUBSET);
            NativeGraphicsBindings.validateColorAttachmentCount(bindings, program.targets().size());
            programs.put(id, new Program(id, program, bindings, FeatureGeometry.attributes(program.vertex()),
                    FeatureGeometry.readsTangent(program.vertex()) ? FeatureGeometry.TANGENT_STRIDE : FeatureGeometry.STRIDE));
        });
        int width = targets.depthView().getWidth(0), height = targets.depthView().getHeight(0);
        // A target has the same format in every stage.
        var stage = targets.stage(OverworldFrameSchedule.MODELS);
        var formats = new EnumMap<FeatureProgram, int[]>(FeatureProgram.class);
        programs.forEach((id, program) -> formats.put(id, targets.attachments(stage, program.targets()).stream()
                .mapToInt(view -> VulkanConst.toVk(view.texture().getFormat())).toArray()));
        graphics = new EarlyPipelines<>(backend.vkDevice(), variant -> programs.get(variant.program()).bindings(), (variant, made, layout) -> {
            var program = programs.get(variant.program());
            var game = variant.layout();
            GraphicsPipelines.createFeaturePipeline(backend.vkDevice(), made, program.compiled(), layout, game == null ? program.stride() : game.stride(), game == null ? program.attributes() : game.attributes(),
                    width, height, formats.get(variant.program()), variant.state());
        });
        var variants = new java.util.LinkedHashSet<Variant>();
        FeatureRoutes.forEach((source, id) -> { if (programs.containsKey(id)) variants.add(variant(source, programs.get(id))); });
        graphics.prepare(variants);
    }

    private Variant variant(RenderPipeline source, Program program) {
        // Captures keep the vertices that a program reads.
        var layout = observer.enabled() ? null : GameModelVertices.layout(source, program.compiled().vertex());
        return new Variant(program.id(), FeatureState.of(source, program.id(), program.targets(), program.compiled().unblended()), layout);
    }

    /** Whether no draw would wait for the driver. */
    boolean ready() { return graphics.settled(); }

    Program program(FeatureProgram id) { return programs.get(id); }

    Pipeline pipeline(RenderPipeline source, Program program) {
        return pipelines.computeIfAbsent(source, unused -> new EnumMap<>(FeatureProgram.class)).computeIfAbsent(program.id(), id -> {
            var variant = variant(source, program);
            return new Pipeline(name(source, id), variant.state(), variant.layout(), graphics.get(variant));
        });
    }

    /** The name in captures and of the shader modules written there. */
    private static String name(RenderPipeline source, FeatureProgram program) {
        return switch (program) {
            case BLOCK -> source.isCull() ? "opaque-block" : "opaque-block-no-cull";
            case ENTITIES -> source == Pipelines.ITEM_CUTOUT ? "opaque-item" : "opaque-entity";
            case ENTITIES_GLINT -> "opaque-armor-glint";
            case HAND -> source == Pipelines.ENTITY_TRANSLUCENT ? "hand-arm" : "hand";
            case HAND_WATER -> "hand-water";
            default -> NAMES.getOrDefault(source, source.getLocation().getPath().replace("pipeline/", "").replace('_', '-'));
        };
    }

    private Placed placed(Program program, OverworldFrameSchedule.Stage stage) {
        return placed.computeIfAbsent(stage, unused -> new EnumMap<>(FeatureProgram.class)).computeIfAbsent(program.id(), id -> new Placed(
                targets.attachments(stage, program.targets()), shared.bind(id.name(), stage, Group.GBUFFERS, program.bindings(),
                program.compiled().contract(), Set.of("tex", "urEntityOverlay", "glintTexture"),
                program.targets().stream().map(stage::current).toList(), true), targets.depthView()));
    }

    private Placed waterMask(Placed place) {
        targets.maskWater();
        if (waterMask == null) waterMask = new Placed(place.attachments(), place.inputs(), targets.waterMaskView());
        return waterMask;
    }

    /** Records draws in their order. Neighbours that differ only in their vertices become one, such as all cows of a herd. */
    void drawAll(Pass pass, List<GameFeatureInputs.FeatureDraw> sources, boolean translucentHand) throws IOException {
        if (game != GameModelVertices.active()) {
            game = !game;
            pipelines.clear();
        }
        for (int first = 0, end; first < sources.size(); first = end) {
            var source = sources.get(first);
            var program = program(source.route().program(translucentHand));
            end = first + 1;
            // Also where a program writes to an image: OpenGL gives no order between the draws of Iris either.
            if (game) while (end < sources.size() && source.joins(sources.get(end))) end++;
            draw(pass, sources.subList(first, end), program, null);
        }
        flush();
    }

    /** One submission of a capture. */
    Drawn draw(Pass pass, GameFeatureInputs.FeatureDraw source, Program program, String evidence) throws IOException {
        return draw(pass, List.of(source), program, evidence);
    }

    /**
     * Records one draw. Call {@link #flush} before anything else is recorded and at the end of the pass.
     *
     * @param evidence the name under which a capture keeps the vertices, or null
     * @return null unless a capture runs
     */
    private Drawn draw(Pass pass, List<GameFeatureInputs.FeatureDraw> sources, Program program, String evidence) throws IOException {
        var source = sources.getFirst();
        var bindings = program.bindings();
        var place = placed(program, pass.stage());
        var type = Pipelines.of(source.type());
        if (Pipelines.masksWater(type) && targets.waterMaskView() != null) place = waterMask(place);
        var item = source.item();
        var modelView = matrix(source.transform().modelView());
        if (pass.shake() != null) modelView = pass.shake().mul(modelView, new Matrix4f());
        boolean entity = source.entity();
        // Iris's entity id does not reach the custom geometry of a bolt. The rays of a dragon have one of their own.
        boolean bolt = type == Pipelines.LIGHTNING, colored = !bolt && type != Pipelines.DRAGON_RAYS;
        var diffuse = diffuse(source);
        var values = observer.enabled() ? new LinkedHashMap<String, UniformBlockWriter.Value>() : null;
        var writer = new UniformBlockWriter(bindings.requiredUniforms());
        for (var member : bindings.requiredUniforms().members()) {
            var value = switch (member.name()) {
                case "entityId" -> UniformBlockWriter.ints(entity && !bolt ? Short.toUnsignedInt((short) source.owner().selectedId()) : 0);
                case "blockEntityId" -> UniformBlockWriter.ints(source.blockEntityId());
                case "currentRenderedItemId" -> UniformBlockWriter.ints(item == null ? 0 : item.renderedItemId());
                case "entityColor" -> colored ? pass.live().get(member.name()) : UniformBlockWriter.floats(0, 0, 0, 0);
                case "atlasSize" -> source.atlas() ? UniformBlockWriter.ints(diffuse.metadata().width(), diffuse.metadata().height())
                        : UniformBlockWriter.ints(0, 0);
                case "urTranslator_modelView" -> UniformBlockWriter.floats(modelView.get(new float[16]));
                case "urTranslator_modelViewProjection" -> UniformBlockWriter.floats(pass.projection().mul(modelView, new Matrix4f()).get(new float[16]));
                case "urTranslator_projection" -> UniformBlockWriter.floats(pass.projection().get(new float[16]));
                case "urTranslator_normalMatrix" -> UniformBlockWriter.floats(modelView.normal(new Matrix3f()).get(new float[9]));
                case "urTranslator_textureMatrix0", "urArmorGlintTransform" ->
                        UniformBlockWriter.floats(matrix(source.transform().textureMatrix()).get(new float[16]));
                case "glintAlpha" -> UniformBlockWriter.floats((float) Minecraft.getInstance().gameRenderer.gameRenderState().optionsRenderState.glintStrength);
                case "urTranslator_fog_start", "urTranslator_fog_end", "urTranslator_fog_scale" -> LiveFrameUniforms.fog(member.name());
                case LegacyShaderTranslator.SHADOW_ALPHA_REFERENCE -> UniformBlockWriter.floats(source.route().alpha());
                default -> pass.live().get(member.name());
            };
            if (value != null) {
                writer.set(member.name(), value);
                if (values != null) values.put(member.name(), value);
            } else throw LiveFrameUniforms.missing(member.name(), program.compiled().vertex().resource());
        }
        byte[] payload = writer.copyBytes();
        // The game sorts translucent quads on upload, and with depth writes their order decides what is visible.
        byte[] vertices = observer.enabled() ? FeatureGeometry.convert(source, program.stride(), true, time(pass)) : null;
        var uniform = pass.memory().uniform(payload);
        var pipeline = pipeline(type, program);
        var model = pipeline.layout == null ? null : GameModelVertices.place(pass.memory(), sources, pipeline.layout, true, null);
        var vertex = model != null ? null : vertices != null ? pass.memory().geometry("live opaque model vertices", vertices, evidence != null)
                : FeatureGeometry.write(pass.memory(), sources, program.stride(), true, time(pass), null);
        var resources = new LinkedHashMap<>(place.inputs().resources());
        resources.put(bindings.requiredUniforms().name(), uniform.uniform());
        for (var binding : bindings.descriptors()) switch (binding.name()) {
            case "tex" -> resources.put("tex", diffuse);
            case "urEntityOverlay" -> resources.put("urEntityOverlay", overlay(source));
            case "glintTexture" -> resources.put("glintTexture", texture(backend.vkDevice(), source.texture("GlintSampler")));
            default -> { }
        }
        MaterialTextures.bind(resources, bindings.descriptors(), (VulkanGpuTextureView) diffuse.lifetimeAnchor());
        var set = pass.memory().descriptors(bindings, resources);
        // The bare arm shares the solid hand's modules.
        if (observer.enabled() && !pipeline.name.equals("hand-arm") && modules.add(pipeline.name)) {
            observer.module(pipeline.name + ".vert", program.compiled().vertex().module().spirv());
            observer.module(pipeline.name + ".frag", program.compiled().fragment().module().spirv());
        }
        int count = model != null ? model.indices() : Math.toIntExact(vertex.size() / program.stride() / 4 * 6);
        var command = new Command(pipeline.graphics, set, vertex, model, count, source.route().shape() == dev.unifiedrenderer.integration.scene.FeatureRoutes.Shape.LINE);
        // The programs that count into an image do so in every draw, which needs a barrier in between.
        boolean stores = program.stores();
        if (stores || batched != null && batched != place && (batched.inputs().copied() || place.inputs().copied()
                || !batched.attachments().equals(place.attachments()) || batched.depth() != place.depth())) flush();
        batch.add(command);
        batched = place;
        if (stores || observer.enabled()) flush();
        RouteCounters.drawn(type, sources.size());
        return values == null ? null : new Drawn(program, pipeline, values, payload, vertices, vertex, count, resources);
    }

    private static float time(Pass pass) {
        return ((UniformBlockWriter.FloatValue) pass.live().get("frameTimeCounter")).components()[0];
    }

    /** Submits what {@link #draw} collected. */
    void flush() {
        if (batch.isEmpty()) return;
        try { submit(batch, batched); }
        finally {
            batch.clear();
            batched = null;
        }
    }

    private void submit(List<Command> draws, Placed place) {
        var attachments = place.attachments();
        var depth = place.depth();
        int mostQuads = 0, mostLines = 0;
        for (var draw : draws) {
            if (draw.lines()) mostLines = Math.max(mostLines, draw.count());
            else mostQuads = Math.max(mostQuads, draw.count());
        }
        var quads = mostQuads == 0 ? null : new Indices(quadIndices.holding(mostQuads).vkBuffer(), VK_INDEX_TYPE_UINT32);
        var lines = mostLines == 0 ? null : Indices.lines(mostLines);
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            place.inputs().copy(commands, stack);
            var colors = VkRenderingAttachmentInfoKHR.calloc(attachments.size(), stack);
            for (int i = 0; i < attachments.size(); i++) attachment(colors.get(i), attachments.get(i));
            var depthInfo = VkRenderingAttachmentInfoKHR.calloc(stack);
            attachment(depthInfo, depth);
            var info = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1).pColorAttachments(colors).pDepthAttachment(depthInfo);
            info.renderArea().extent().set(depth.getWidth(0), depth.getHeight(0));
            vkCmdBeginRenderingKHR(commands, info);
            var vertexBuffer = stack.mallocLong(1);
            var vertexOffset = stack.mallocLong(1);
            long bound = 0;
            Indices indexed = null;
            for (var draw : draws) {
                var indices = draw.lines() ? lines : quads;
                if (indices != indexed) {
                    indexed = indices;
                    vkCmdBindIndexBuffer(commands, indices.buffer(), 0, indices.type());
                }
                if (draw.graphics().pipeline != bound) {
                    bound = draw.graphics().pipeline;
                    vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, bound);
                }
                draw.set().bind(commands, draw.graphics().layout);
                if (draw.model() != null) draw.model().bind(commands, stack);
                else vkCmdBindVertexBuffers(commands, 0, vertexBuffer.put(0, draw.vertex().handle()), vertexOffset.put(0, draw.vertex().offset()));
                vkCmdDrawIndexed(commands, draw.count(), 1, 0, 0, 0);
            }
            vkCmdEndRenderingKHR(commands);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not end the feature draws");
            encoder.execute(commands);
        }
    }

    static void attachment(VkRenderingAttachmentInfo info, VulkanGpuTextureView view) {
        info.sType$Default().imageView(view.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE);
    }

    // The Iris untextured draw binds opaque white to tex and has no UV0 attribute.
    private NativeGraphicsDescriptors.ImageResource diffuse(GameFeatureInputs.FeatureDraw source) {
        var texture = source.texture("Sampler0");
        if (texture == null) {
            if (white == null) {
                white = createUntexturedWhite();
                whiteView = (VulkanGpuTextureView) RenderSystem.getDevice().createTextureView(white);
            }
            return untexturedWhite(backend.vkDevice(), whiteView);
        }
        var view = (VulkanGpuTextureView) texture.textureView();
        if (view.texture().getFormat() != GpuFormat.R8_UNORM) return texture(backend.vkDevice(), texture);
        long page = glyphPages.computeIfAbsent(view, this::glyphPage);
        return new NativeGraphicsDescriptors.ImageResource(backend.vkDevice(), page, ((VulkanGpuSampler) texture.sampler()).vkSampler(),
                VK_IMAGE_LAYOUT_GENERAL, metadata(view), view);
    }

    private long glyphPage(VulkanGpuTextureView view) {
        return NativePackResources.rearranged(backend.vkDevice(), view, VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_R,
                VK_COMPONENT_SWIZZLE_R, VK_COMPONENT_SWIZZLE_R);
    }

    /** Once per frame: drops the views of glyph pages that the game has closed. */
    void releaseClosedPages() {
        if (glyphPages.isEmpty()) return;
        glyphPages.entrySet().removeIf(page -> {
            if (!page.getKey().isClosed()) return false;
            long view = page.getValue();
            encoder.queueForDestroy(() -> vkDestroyImageView(backend.vkDevice(), view, null));
            return true;
        });
    }

    /** Iris binds the shared overlay texture even when the vanilla pipeline has none. */
    private NativeGraphicsDescriptors.ImageResource overlay(GameFeatureInputs.FeatureDraw source) {
        var own = source.texture("Sampler1");
        if (own != null) return texture(backend.vkDevice(), own);
        var view = (VulkanGpuTextureView) Minecraft.getInstance().gameRenderer.overlayTexture().getTextureView();
        return textureResource(backend.vkDevice(), view, (VulkanGpuSampler) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
    }

    static NativeGraphicsDescriptors.ImageResource texture(org.lwjgl.vulkan.VkDevice device,
                                                           net.minecraft.client.renderer.rendertype.PreparedRenderType.Texture texture) {
        return textureResource(device, (VulkanGpuTextureView) texture.textureView(), (VulkanGpuSampler) texture.sampler());
    }

    /** A 1x1 opaque white texture; the caller owns it and its views. */
    static VulkanGpuTexture createUntexturedWhite() {
        var device = RenderSystem.getDevice();
        var texture = (VulkanGpuTexture) device.createTexture("Untextured diffuse white",
                GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
        try (var stack = MemoryStack.stackPush()) {
            device.createCommandEncoder().writeToTexture(texture, stack.malloc(4).putInt(-1).flip(), 0, 0, 0, 0, 1, 1);
        }
        return texture;
    }

    static NativeGraphicsDescriptors.ImageResource untexturedWhite(org.lwjgl.vulkan.VkDevice device, VulkanGpuTextureView view) {
        return textureResource(device, view, (VulkanGpuSampler) RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
    }

    private static NativeGraphicsDescriptors.ImageResource textureResource(org.lwjgl.vulkan.VkDevice device,
                                                                           VulkanGpuTextureView view, VulkanGpuSampler sampler) {
        if (view.texture().getFormat() != GpuFormat.RGBA8_UNORM)
            throw new IllegalStateException("Unexpected live feature texture format " + view.texture().getFormat());
        return new NativeGraphicsDescriptors.ImageResource(device, view.vkImageView(), sampler.vkSampler(), VK_IMAGE_LAYOUT_GENERAL, metadata(view), view);
    }

    /** The metadata carries the view's layer count; its mip chain stays the owner's. */
    private static NativeGraphicsBindings.ImageMetadata metadata(VulkanGpuTextureView view) {
        return new NativeGraphicsBindings.ImageMetadata(NativeGraphicsBindings.Dimension.D2, NativeGraphicsBindings.Scalar.FLOAT,
                "rgba8", false, false, view.getWidth(0), view.getHeight(0), 1, view.texture().getDepthOrLayers(), 1);
    }

    static Matrix4f matrix(List<Float> values) {
        var words = new float[16];
        for (int i = 0; i < words.length; i++) words[i] = values.get(i);
        return new Matrix4f().set(words);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        batch.clear();
        quadIndices.close();
        if (whiteView != null) whiteView.close();
        if (white != null) white.close();
        encoder.queueForDestroy(this);
    }

    boolean retired() { return retired; }

    @Override public void destroy() {
        var device = backend.vkDevice();
        glyphPages.values().forEach(view -> vkDestroyImageView(device, view, null));
        glyphPages.clear();
        graphics.destroy();
        retired = true;
    }
}
