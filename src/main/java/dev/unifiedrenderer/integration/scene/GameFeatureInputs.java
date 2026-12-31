package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.game.Pipelines;
import dev.unifiedrenderer.game.Models;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.unifiedrenderer.integration.GameInputDispatch;
import dev.unifiedrenderer.integration.MinecraftFrameInputs;
import dev.unifiedrenderer.shader.runtime.EndRoute;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.AbstractClientPlayer;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import net.minecraft.client.renderer.entity.state.AvatarRenderState;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.entity.state.ZombieVillagerRenderState;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.SolidBucketItem;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4f;

import java.util.ArrayList;
import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Associates native staged vertices with the submission that emitted them, within one rendered world frame. */
public final class GameFeatureInputs {
    /** Of one world frame. More than this and the game draws the frame, until a frame fits again. */
    private static final int MAX_SUBMITS = 16384, MAX_NATIVE_DRAWS = 16384, MAX_SPANS = 32768;
    private static final boolean SPECIAL_FEATURES = dev.unifiedrenderer.integration.RenderMode.feature("unifiedrenderer.persistentOverworldSpecialFeatures");
    /** Scene entity_translucent models, item_translucent items and the special particle groups, drawn by Iris with
     *  entities_translucent (iris-translucent-entities-r3). Default-on with the special features; opt out with false. */
    public static final boolean TRANSLUCENT_ENTITIES = SPECIAL_FEATURES
            && Boolean.parseBoolean(System.getProperty("unifiedrenderer.persistentOverworldTranslucentEntities", "true"));
    /** Iris resets its entity ID to 0 after each entity render; a particle-submitted model keeps that value. */
    public static final String ELDER_GUARDIAN_PARTICLE = "particle:elder_guardian";
    /** World text (name tags and sign text) and the boat water mask, as Iris draws them (iris-det-x2). Needs translucent entities. */
    public static final boolean WORLD_TEXT = TRANSLUCENT_ENTITIES
            && Boolean.parseBoolean(System.getProperty("unifiedrenderer.persistentOverworldText", "true"));
    /** The opaque scene and shadow casters need each item render's identity. */
    public static final boolean TAG_ITEMS = dev.unifiedrenderer.integration.RenderMode.feature("unifiedrenderer.persistentOverworldOpaqueBlocks");
    /** The owner of what the level itself submits. */
    private static final Owner WORLD = new Owner(Kind.WORLD, "world", "world", 0, null);
    private static final String FLAME = "minecraft:entity_flame";
    private static Frame active;
    private static String rejection;

    private GameFeatureInputs() {}

    public enum Kind { ENTITY, BLOCK_ENTITY, HAND, MOVING_BLOCK, WORLD }
    /** When the game draws a submission. */
    public enum Phase { SOLID, TRANSLUCENT, AFTER_TERRAIN, SEE_THROUGH }
    public record Owner(Kind kind, String identity, String selectedKey, int selectedId, String hand) {}
    public record RenderedItem(String item, String model, String selectedKey, int renderedItemId,
                               boolean blockItem, Integer blockEntityIdOverride) {}

    /** Native item render states can outlive a frame. Retain only the registry item and model key. */
    public record ItemIdentity(Item item, Identifier model) {
        public static ItemIdentity of(ItemStack stack) {
            return stack.isEmpty() ? null : new ItemIdentity(stack.getItem(), stack.get(DataComponents.ITEM_MODEL));
        }
    }
    public interface ItemState {
        void unifiedRenderer$featureItem(ItemIdentity item);
    }
    public interface BuilderVertices {
        int unifiedRenderer$featureVertexCount();
    }
    public interface StagedDraw extends BuilderVertices {
        VertexFormat unifiedRenderer$featureFormat();
        int unifiedRenderer$featureVertexOffset();
        /** Null when the game keeps the order of the quads. */
        com.mojang.blaze3d.vertex.VertexSorting unifiedRenderer$featureSorting();
    }

    public record Transform(List<Float> modelView, List<Float> textureMatrix) {}
    public record BlockMaterial(String block, Map<String, String> properties, int selectedId) {}
    /** @param pose empty, like the normal, unless the End's evidence asks for it */
    public record Submission(Owner owner, RenderedItem item, String producer, String displayContext,
                             Integer light, Integer overlay, Integer modelTint, List<Float> pose, List<Float> normal,
                             BlockMaterial blockMaterial) {}
    /** Vertex ranges are in vertex order, independent of the native index sort. */
    public record Span(int firstVertex, int vertices, Submission submission) {}
    public record Draw(String renderType, String pipeline, String renderPass, String topology, String indexType,
                       boolean sortedIndices, int stride, int vertices, long vertexByteOffset, long bufferBytes,
                       int baseVertex, int firstIndex, int indexCount, long indexBufferBytes, int indexElementBytes,
                       long dynamicOffset, long dynamicBytes,
                       List<String> textures, Transform transform, List<Span> spans) {}
    /**
     * Geometry of one submission, retained before the staged upload releases its CPU bytes.
     *
     * @param sorted whether the game orders the quads by distance when it uploads them
     * @param light  the packed lightmap coordinates of the submission, for a vertex format that drops them
     * @param uploaded the game's buffer with the same bytes at {@code stageVertexOffset}, for this frame, or null
     */
    public record FeatureDraw(PreparedRenderType type, FeatureRoutes.Draw route, Transform transform, Owner owner, ByteBuffer vertices,
                              boolean sorted, int stageVertexOffset, int preparedGroup, String casterKey, RenderedItem item, int light, VulkanGpuBuffer uploaded) {
        public boolean entity() { return owner.kind() == Kind.ENTITY; }

        /** Whether one draw can hold this submission and then the other. */
        public boolean joins(FeatureDraw next) {
            // Each of the game's draws has a place of its own for its transform, whatever is in it.
            boolean alike = type == next.type || Pipelines.of(type) == Pipelines.of(next.type) && type.textures().equals(next.type.textures());
            return route == next.route && alike && (transform == next.transform || transform.equals(next.transform))
                    && entity() == next.entity() && owner.selectedId() == next.owner.selectedId() && blockEntityId() == next.blockEntityId()
                    && (item == null ? 0 : item.renderedItemId()) == (next.item == null ? 0 : next.item.renderedItemId());
        }

        /** Null when the pipeline has no such texture. */
        public PreparedRenderType.Texture texture(String sampler) {
            if (route.shape() == FeatureRoutes.Shape.PORTAL) sampler = sampler.equals("Sampler0") ? route.shape().diffuse() : "";
            for (var texture : type.textures()) if (texture.name().equals(sampler)) return texture;
            return null;
        }

        /** Whether the draw samples a stitched atlas, which is when Iris gives atlasSize a value. */
        public boolean atlas() {
            var texture = texture("Sampler0");
            String label = texture == null ? null : texture.textureView().texture().getLabel();
            return label != null && label.contains("/atlas/");
        }

        /** Iris marks block items and block models with 1; otherwise this is the block entity's material. */
        public int blockEntityId() {
            if (item != null && item.blockEntityIdOverride() != null) return item.blockEntityIdOverride();
            return owner.kind() == Kind.BLOCK_ENTITY ? owner.selectedId() : 0;
        }
    }

    private record Context(Owner owner, ItemIdentity item, BlockMaterial blockMaterial) {}
    private record BuilderStart(StagedVertexBuffer.Draw draw, int prefix, int vertices, PreparedRenderType type) {}
    /** A builder opened before the first submission that writes into it. */
    private static final class SharedBuilder {
        final BufferBuilder builder;
        final BuilderStart start;
        boolean used;
        SharedBuilder(BufferBuilder builder, BuilderStart start) {
            this.builder = builder;
            this.start = start;
        }
    }
    private record Placement(Phase phase, int order) {}
    private static final class Emission {
        final Submission submit;
        /** The builders it writes into, almost always one. */
        final List<BufferBuilder> builders = new ArrayList<>(2);
        final List<BuilderStart> starts = new ArrayList<>(2);
        Emission(Submission submit) { this.submit = submit; }
        boolean writes(BufferBuilder builder) {
            for (int i = 0; i < builders.size(); i++) if (builders.get(i) == builder) return true;
            return false;
        }
        void start(BufferBuilder builder, BuilderStart start) {
            builders.add(builder);
            starts.add(start);
        }
    }
    private static final class Frame {
        final SelectedFeatureIds ids;
        final Map<Object, Context> submits = new IdentityHashMap<>();
        final Map<StagedVertexBuffer.Draw, List<Span>> draws = new LinkedHashMap<>();
        final Map<GpuBufferSlice, Transform> transforms = new IdentityHashMap<>();
        final Map<StagedVertexBuffer.Draw, PreparedRenderType> shadowTypes = new IdentityHashMap<>();
        final Map<StagedVertexBuffer.Draw, Object> drawGroups = new IdentityHashMap<>();
        final Map<Object, Placement> groupOrder = new IdentityHashMap<>();
        final Map<StagedVertexBuffer.Draw, Map<Integer, byte[]>> opaqueVertices = new IdentityHashMap<>();
        final Map<StagedVertexBuffer.Draw, VulkanGpuBuffer> uploaded = new IdentityHashMap<>();
        final Map<Owner, String> casterKeys = new IdentityHashMap<>();
        final boolean opaqueBlocks;
        boolean hand;
        /** The separate light-space submission built for the shadow model casters. */
        boolean shadowCasters;
        final ArrayList<ItemIdentity> items = new ArrayList<>();
        Owner owner;
        /** The held stack of the current HAND owner: its item render state was resolved before this capture. */
        ItemIdentity handItem;
        Emission emission;
        PreparedRenderType builderType;
        Object preparingGroup;
        SharedBuilder shared;
        boolean ordered;
        /** The group being prepared belongs to the game, which draws it over the finished image. */
        boolean overlay;
        String casterKey;
        int spanCount;
        Frame(SelectedFeatureIds ids, boolean opaqueBlocks) {
            this.ids = ids;
            this.opaqueBlocks = opaqueBlocks;
        }
        /** The light's and the hand's own submissions are part of a frame that already fits. */
        boolean full(int count, int limit) { return count >= limit && !hand && !shadowCasters; }
    }

    public static void beginFrame() {
        rejection = null;
        boolean opaqueBlocks = dev.unifiedrenderer.integration.RenderMode.feature("unifiedrenderer.persistentOverworldOpaqueBlocks");
        if (!opaqueBlocks) return;
        RenderSystem.assertOnRenderThread();
        if (active != null) {
            reject(new IllegalStateException("Feature draw frame reentered"));
            return;
        }
        SceneInputSession.current().ifPresent(config -> active = new Frame(config.featureIds(), opaqueBlocks));
    }

    public static void endFrame(boolean rendered) {
        Frame frame = active;
        active = null;
        if (frame == null || !rendered) return;
        try {
            require(frame.owner == null && frame.items.isEmpty() && frame.emission == null
                            && frame.builderType == null && frame.preparingGroup == null,
                    "Native feature scope did not close");
        } catch (RuntimeException failure) {
            reject(failure);
        }
    }

    /** Why this frame's submissions are incomplete, or null. */
    public static String rejection() { return rejection; }

    public static boolean capturing() {
        return active != null && RenderSystem.isOnRenderThread();
    }

    public static boolean capturingOpaqueBlocks() { return capturing() && active.opaqueBlocks; }

    public static void enterPreparedGroup(Object group) {
        if (!capturingOpaqueBlocks()) return;
        require(active.preparingGroup == null, "Native feature groups cannot nest");
        active.preparingGroup = group;
    }

    public static void leavePreparedGroup() {
        if (!capturingOpaqueBlocks()) return;
        active.preparingGroup = null;
        var shared = active.shared;
        active.shared = null;
        boolean overlay = active.overlay;
        active.overlay = false;
        if (overlay || shared == null || shared.used || shared.start.type() == null) return;
        var pipeline = Pipelines.of(shared.start.type());
        var route = FeatureRoutes.route(pipeline);
        if (route == null || route.drawn()) RouteCounters.skipped(pipeline, "nothing says who submitted it");
    }

    /** The current group is one of the game's debug shapes. */
    public static void overlayGroup() { if (capturingOpaqueBlocks()) active.overlay = true; }

    public interface PreparedOrder {
        Map<FeatureRenderPhase<?>, List<?>> unifiedRenderer$groupsByPhase();
    }

    /** Read the prepared phase lists while their owning frame is still open. The order is the one they are executed in. */
    public static void preparedOrder(SubmitNodeStorage submits, FeatureRenderDispatcher.PreparedFrame prepared) {
        if (!capturingOpaqueBlocks()) return;
        var groups = ((PreparedOrder) (Object) prepared).unifiedRenderer$groupsByPhase();
        var collections = submits.getSubmitsPerOrder().values();
        for (var c : collections) place(groups, Phase.SOLID, c.solid);
        for (var c : collections) place(groups, Phase.TRANSLUCENT, c.translucentModels, c.nameTags, c.texts, c.translucentCustomGeometry);
        for (var c : collections) place(groups, Phase.TRANSLUCENT, c.shapeOutlines, Models.shapes(c, false));
        for (var c : collections) place(groups, Phase.TRANSLUCENT, c.translucentBlocksAndItems, c.breakingOverlay, c.waterMask);
        for (var c : collections) place(groups, Phase.AFTER_TERRAIN, c.afterTerrain);
        place(groups, Phase.SEE_THROUGH, Models.seeThrough(submits));
        active.ordered = true;
    }

    private static void place(Map<FeatureRenderPhase<?>, List<?>> groups, Phase phase, FeatureRenderPhase<?>... sources) {
        for (var source : sources) for (var group : groups.getOrDefault(source, List.of()))
            active.groupOrder.putIfAbsent(group, new Placement(phase, active.groupOrder.size()));
    }

    public static List<FeatureDraw> captureShadowModels(MinecraftFrameInputs.Snapshot snapshot, Runnable prepare) {
        GameInputDispatch.requireActive(snapshot, GameInputDispatch.Boundary.BEFORE_SCENE);
        var scene = active;
        require(scene != null && scene.owner == null && scene.emission == null && scene.builderType == null,
                "Shadow model capture requires completed scene staging");
        active = new Frame(scene.ids, true);
        active.shadowCasters = true;
        try {
            prepare.run();
            return draws(snapshot, null);
        } finally {
            active = scene;
        }
    }

    /**
     * Stages a separate first-person hand submission and returns its geometry. Iris draws the hands from their own
     * submissions too.
     */
    public static List<FeatureDraw> captureHandModels(MinecraftFrameInputs.Snapshot snapshot, Runnable prepare) {
        GameInputDispatch.requireActive(snapshot, GameInputDispatch.Boundary.BEFORE_SCENE);
        var scene = active;
        require(scene != null && scene.owner == null && scene.emission == null && scene.builderType == null,
                "Hand model capture requires completed scene staging");
        active = new Frame(scene.ids, true);
        active.hand = true;
        try {
            prepare.run();
            return draws(snapshot, null);
        } finally {
            active = scene;
        }
    }

    public static void submitShadowModel(String key, Runnable submit) {
        require(capturingOpaqueBlocks() && active.casterKey == null, "Nested shadow model submission");
        active.casterKey = key;
        try {
            submit.run();
        } finally {
            active.casterKey = null;
        }
    }

    public static void enterShadowBuilder(PreparedRenderType type) {
        if (!capturingOpaqueBlocks()) return;
        if (active.emission == null && !active.opaqueBlocks) return;
        if (active.builderType != null) {
            reject(new IllegalStateException("Feature builder scope reentered"));
            return;
        }
        active.builderType = type;
    }

    public static void exitShadowBuilder() {
        if (capturingOpaqueBlocks()) active.builderType = null;
    }

    /** Null for a submission that this capture does not draw. */
    private static FeatureRoutes.Draw route(Submission submission, RenderPipeline pipeline) {
        if (submission == null || (submission.owner().kind() == Kind.HAND) != active.hand) return null;
        return FeatureRoutes.resolve(pipeline, submission.owner().kind(), active.shadowCasters);
    }

    /** Why a routed draw cannot be drawn after all, or null. */
    private static String problem(PreparedRenderType type, FeatureRoutes.Draw route) {
        var pipeline = Pipelines.of(type);
        var format = pipeline.getVertexFormatBinding(0);
        if (pipeline.getPrimitiveTopology() != route.shape().topology()) return "it is made of " + pipeline.getPrimitiveTopology();
        if (!switch (route.shape()) {
            case MODEL -> Models.entity(format);
            case BLOCK -> format.equals(DefaultVertexFormat.BLOCK);
            case LINE -> format.equals(DefaultVertexFormat.POSITION_COLOR_NORMAL_LINE_WIDTH);
            case LEASH -> format.equals(DefaultVertexFormat.POSITION_COLOR_LIGHTMAP);
            case PLAIN, TRIANGLES, TEXT, PORTAL -> format.contains("Position");
            case PLATE -> format.contains("Color");
            case NONE -> false;
        }) return "its vertex format is " + format;
        boolean textured = !format.contains("UV0"), glint = !route.program().glint();
        for (var texture : type.textures()) {
            boolean diffuse = texture.name().equals(route.shape().diffuse());
            if (!diffuse && !texture.name().equals("GlintSampler")) continue;
            if (texture.textureView().isClosed()) return "its texture is closed";
            var pixels = texture.textureView().texture().getFormat();
            if (pixels != GpuFormat.RGBA8_UNORM && !(diffuse && route.shape() == FeatureRoutes.Shape.TEXT && pixels == GpuFormat.R8_UNORM))
                return "its texture format is " + pixels;
            if (diffuse) textured = true;
            else glint = true;
        }
        return !textured ? "it has no texture" : !glint ? "it has no glint texture" : null;
    }

    /** The game has copied these draws into its vertex buffer. */
    public static void uploaded(List<StagedVertexBuffer.Draw> draws, com.mojang.renderpearl.api.buffers.GpuBuffer vertices) {
        if (!capturingOpaqueBlocks() || !(vertices instanceof VulkanGpuBuffer buffer)) return;
        for (var draw : draws) active.uploaded.put(draw, buffer);
    }

    public static void retainOpaqueVertices(StagedVertexBuffer.Draw draw, int firstVertex, MeshData mesh) {
        if (!capturingOpaqueBlocks()) return;
        var spans = active.draws.getOrDefault(draw, List.of());
        var type = active.shadowTypes.get(draw);
        if ((type == null || spans.stream().noneMatch(span -> route(span.submission(), Pipelines.of(type)) != null))
                && (active.emission == null || active.emission.starts.stream().noneMatch(start ->
                        start.draw() == draw && start.type() != null && route(active.emission.submit, Pipelines.of(start.type())) != null))) return;
        var data = mesh.vertexBuffer().duplicate();
        var bytes = new byte[data.remaining()];
        data.get(bytes);
        var segments = active.opaqueVertices.computeIfAbsent(draw, unused -> new LinkedHashMap<>());
        require(segments.putIfAbsent(firstVertex, bytes) == null, "Repeated staged opaque vertex range");
    }

    /**
     * What the pack draws of the prepared submissions, in the game's order. A submission that cannot be drawn is left out
     * and counted.
     *
     * @param phase null for everything that a separate light or hand submission draws, solid parts first
     */
    public static List<FeatureDraw> draws(MinecraftFrameInputs.Snapshot snapshot, Phase phase) {
        GameInputDispatch.requireActive(snapshot, GameInputDispatch.Boundary.BEFORE_SCENE);
        require(capturingOpaqueBlocks() && active.emission == null && active.builderType == null,
                "Feature geometry is outside its prepared world frame");
        var result = new ArrayList<FeatureDraw>();
        for (var entry : active.draws.entrySet()) {
            var staged = entry.getKey();
            var type = active.shadowTypes.get(staged);
            if (type == null) continue;
            var pipeline = Pipelines.of(type);
            int order = 0;
            if (active.ordered) {
                // Groups in no known phase belong to outlines and other passes that the game keeps.
                var placement = active.groupOrder.get(active.drawGroups.get(staged));
                if (placement == null || phase != null && placement.phase() != phase) continue;
                order = placement.order();
            }
            if (FeatureRoutes.route(pipeline) == null) {
                RouteCounters.skipped(pipeline, "the pipeline is unknown");
                continue;
            }
            var state = (StagedDraw) staged;
            int stride = state.unifiedRenderer$featureFormat().getVertexSize();
            var segments = active.opaqueVertices.getOrDefault(staged, Map.of());
            var transform = active.transforms.get(type.dynamicTransforms());
            var uploaded = active.uploaded.get(staged);
            FeatureRoutes.Draw known = null;
            String trouble = null;
            for (var span : entry.getValue()) {
                var submission = span.submission();
                var route = route(submission, pipeline);
                if (route == null) continue;
                if (route != known) {
                    known = route;
                    trouble = problem(type, route);
                }
                String problem = dev.unifiedrenderer.integration.FrameCheck.takeBrokenDraw() ? "the tour broke it" : trouble;
                var vertices = retained(segments, span, stride,
                        Pipelines.of(type).getPrimitiveTopology() == PrimitiveTopology.TRIANGLES ? 3 : 4);
                if (problem == null && transform == null) problem = "its transform is missing";
                if (problem == null && vertices == null) problem = "its vertices are missing";
                if (problem != null) {
                    RouteCounters.skipped(pipeline, problem);
                    continue;
                }
                var owner = submission.owner();
                result.add(new FeatureDraw(type, route, transform, owner, vertices, state.unifiedRenderer$featureSorting() != null,
                        state.unifiedRenderer$featureVertexOffset() + span.firstVertex() * stride, order,
                        active.casterKeys.getOrDefault(owner, owner.identity()), item(submission),
                        submission.light() == null ? LightCoordsUtil.FULL_BRIGHT : submission.light(), uploaded));
            }
        }
        // PreparedFrame determines the group order separately for each frame and phase.
        // In particular the two custom translucent groups swap across real Iris launches.
        // The upload offset only orders spans within the same prepared group.
        result.sort(Comparator.comparingInt(FeatureDraw::preparedGroup)
                .thenComparingInt(FeatureDraw::stageVertexOffset));
        return result;
    }

    private static ByteBuffer retained(Map<Integer, byte[]> segments, Span span, int stride, int corners) {
        if (span.firstVertex() % corners != 0 || span.vertices() % corners != 0) return null;
        for (var segment : segments.entrySet()) {
            int first = segment.getKey(), count = segment.getValue().length / stride;
            if (span.firstVertex() < first || span.firstVertex() + span.vertices() > first + count) continue;
            return ByteBuffer.wrap(segment.getValue(), (span.firstVertex() - first) * stride, span.vertices() * stride)
                    .slice().asReadOnlyBuffer().order(java.nio.ByteOrder.LITTLE_ENDIAN);
        }
        return null;
    }

    /** Iris gives a block model the identity of a block item. */
    private static RenderedItem item(Submission submission) {
        var block = submission.blockMaterial();
        if (submission.item() != null || block == null || !submission.producer().equals("BLOCK_MODEL")) return submission.item();
        return new RenderedItem(block.block(), null, block.block(), Math.max(block.selectedId(), 0), true, 1);
    }

    /** Iris names the beams of a crystal, and the Euphoria Patches mod the rays of a dying dragon, apart from their entity. */
    public static Owner enterEndRoute(EndRoute route) {
        if (!capturing()) return null;
        return enter(new Owner(Kind.ENTITY, route.key(), route.key(), active.ids.entity(route.key()), null));
    }

    public static Owner enterEntity(EntityRenderState state) {
        if (!capturing()) return null;
        try {
            String id = BuiltInRegistries.ENTITY_TYPE.getKey(state.entityType).toString();
            String key = id;
            if (state instanceof ZombieVillagerRenderState zombie && zombie.isConverting
                    && active.ids.entities().containsKey("minecraft:zombie_villager_converting")) {
                key = "minecraft:zombie_villager_converting";
            } else if (state instanceof AvatarRenderState avatar
                    && Minecraft.getInstance().getCameraEntity() instanceof AbstractClientPlayer camera
                    && avatar.id == camera.getId() && active.ids.entities().containsKey("minecraft:current_player")) {
                key = "minecraft:current_player";
            }
            return enter(new Owner(Kind.ENTITY, id, key, active.ids.entity(key), null));
        } catch (RuntimeException failure) {
            reject(failure);
            return null;
        }
    }

    public static Owner enterBlockEntity(BlockState state) {
        if (!capturing()) return null;
        try {
            var material = SceneInputSession.resolve(state);
            String id = material.state().blockId();
            return enter(new Owner(Kind.BLOCK_ENTITY, id, id, material.resolution().materialId(), null));
        } catch (RuntimeException failure) {
            reject(failure);
            return null;
        }
    }

    public static Owner enterHand(InteractionHand hand, ItemStack stack) {
        if (!capturing()) return null;
        try {
            String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
            String key = stack.getOrDefault(DataComponents.ITEM_MODEL, Identifier.parse(id)).toString();
            active.handItem = ItemIdentity.of(stack);
            return enter(new Owner(Kind.HAND, id, key, active.ids.item(key), hand.name()));
        } catch (RuntimeException failure) {
            reject(failure);
            return null;
        }
    }

    private static Owner enter(Owner owner) {
        Owner previous = active.owner;
        if (active.casterKey != null) active.casterKeys.put(owner, active.casterKey);
        active.owner = owner;
        return previous;
    }

    /** ElderGuardianParticleGroup submits its model outside EntityRenderDispatcher, with no entity ID (0 under Iris). */
    public static Owner enterParticleModel(String key) {
        if (!capturing() || !TRANSLUCENT_ENTITIES) return null;
        return enter(new Owner(Kind.ENTITY, key, key, 0, null));
    }

    public static void exitOwner(Owner previous) {
        if (capturing()) active.owner = previous;
    }

    public static void enterItem(ItemIdentity item) {
        if (!capturing()) return;
        if (active.items.size() == 16) {
            reject(new IllegalStateException("Native item submission nesting exceeds its capture budget"));
            return;
        }
        active.items.add(item);
    }

    /** Iris names a trim's material after its palette: {@code trim_gold}. Ends with {@link #exitItem}. */
    public static void enterTrim(ItemStack stack) {
        if (!capturing()) return;
        String palette = Models.trimColors(stack.get(DataComponents.TRIM).material().value());
        enterItem(new ItemIdentity(stack.getItem(), Identifier.withDefaultNamespace("trim_" + palette.substring(palette.lastIndexOf('/') + 1))));
    }

    public static void exitItem() {
        if (capturing()) active.items.removeLast();
    }

    public static void captureSubmit(Object submit) {
        if (!capturing()) return;
        // World destruction overlays have no enclosing entity. Only accept vanilla's solid decal.
        if (SPECIAL_FEATURES && capturingOpaqueBlocks() && !active.shadowCasters && !active.hand
                && cracks(submit)) {
            var id = Pipelines.CRUMBLING.getLocation().toString();
            active.submits.put(submit, new Context(new Owner(Kind.MOVING_BLOCK, id, id, 0, null), null, null));
        } else if (submit instanceof net.minecraft.client.renderer.feature.FlameFeatureRenderer.Submit) {
            // Iris names the fire on an entity itself, whatever burns.
            var burning = active.owner;
            active.owner = new Owner(Kind.ENTITY, FLAME, FLAME, active.ids.entity(FLAME), null);
            if (active.casterKey != null) active.casterKeys.put(active.owner, active.casterKey);
            try { captureSubmit(submit, (BlockState) null); }
            finally { active.owner = burning; }
        } else if (active.owner != null || active.opaqueBlocks) captureSubmit(submit, (BlockState) null);
    }

    /** The cracks of a block being broken, drawn by the game or by Fabric. */
    private static boolean cracks(Object submit) {
        var type = submit instanceof net.minecraft.client.renderer.feature.BlockModelFeatureRenderer.Submit model ? model.renderType()
                : submit instanceof FabricSubmit model ? model.renderTypeFunction().apply(net.minecraft.client.renderer.chunk.ChunkSectionLayer.SOLID) : null;
        return type != null && Pipelines.of(type) == Pipelines.CRUMBLING;
    }

    /** A moving block can originate from an entity, a block entity or the world renderer. */
    public static void captureMovingSubmit(Object submit, BlockState state) {
        if (capturing()) captureSubmit(submit, state);
    }

    private static void captureSubmit(Object submit, BlockState state) {
        if (active.full(active.submits.size(), MAX_SUBMITS)) {
            reject(new IllegalStateException("Native feature submissions exceed the frame capture budget"));
            return;
        }
        try {
            Owner owner = active.owner;
            BlockMaterial block = null;
            if (state != null) {
                var material = SceneInputSession.resolve(state);
                block = new BlockMaterial(material.state().blockId(), material.state().properties(),
                        material.resolution().materialId());
                if (owner == null) owner = new Owner(Kind.MOVING_BLOCK, block.block(), block.block(), block.selectedId(), null);
            }
            if (owner == null) owner = WORLD;
            ItemIdentity item = active.items.isEmpty() ? null : active.items.getLast();
            // An item render state may be untagged; a held item falls back to the owner's own stack.
            if (item == null && owner.kind() == Kind.HAND && !active.items.isEmpty()) item = active.handItem;
            active.submits.put(submit, new Context(owner, item, block));
        } catch (RuntimeException failure) {
            reject(failure);
        }
    }

    public static boolean beginEmission(Object submit, PoseStack.Pose pose, String producer, String displayContext,
                                        Integer light, Integer overlay, Integer modelTint) {
        if (!capturing()) return false;
        Context context = active.submits.get(submit);
        if (context == null) return false;
        try {
            require(active.emission == null, "Native feature emission reentered");
            RenderedItem item = context.item == null ? null : renderedItem(context.item);
            active.emission = new Emission(new Submission(context.owner, item, producer, displayContext, light,
                    overlay, modelTint, List.of(), List.of(),
                    context.blockMaterial));
            return true;
        } catch (RuntimeException failure) {
            reject(failure);
            return false;
        }
    }

    /** An item or a block model that Fabric draws. */
    public static void beginEmission(FabricSubmit submit) {
        if (!capturing()) return;
        var context = submit.displayContext();
        beginEmission(submit, submit.pose(), context != null ? "ITEM" : "BLOCK_MODEL", context != null ? context.name() : null,
                submit.lightCoords(), submit.overlayCoords(), context != null ? null : submit.tintColor());
    }

    /** Text submits carry a bare pose matrix rather than a pose stack entry. */
    public static boolean beginEmission(Object submit, org.joml.Matrix4fc pose, String producer, int light) {
        var entry = new PoseStack().last();
        entry.pose().set(pose);
        entry.normal().set(pose).invert().transpose();
        return beginEmission(submit, entry, producer, null, light, null, null);
    }

    private static RenderedItem renderedItem(ItemIdentity actual) {
        String id = BuiltInRegistries.ITEM.getKey(actual.item).toString();
        String model = actual.model == null ? null : actual.model.toString();
        if (actual.item instanceof BlockItem block && !(actual.item instanceof SolidBucketItem)) {
            var material = SceneInputSession.resolve(block.getBlock().defaultBlockState());
            int selectedId = material.resolution().match().isPresent() ? material.resolution().materialId() : 0;
            return new RenderedItem(id, model, material.state().blockId(), selectedId, true, 1);
        }
        String key = model == null ? id : model;
        return new RenderedItem(id, model, key, active.ids.item(key), false, null);
    }

    public static void builder(StagedVertexBuffer.Draw draw, int appendedVertices, BufferBuilder builder) {
        if (!capturing() || active.emission == null && !active.opaqueBlocks) return;
        if (active.preparingGroup != null) {
            var prior = active.drawGroups.putIfAbsent(draw, active.preparingGroup);
            require(prior == null || prior == active.preparingGroup, "One staged draw belongs to multiple feature groups");
        }
        if (active.emission == null) {
            active.shared = new SharedBuilder(builder, new BuilderStart(draw, appendedVertices, vertexCount(builder), active.builderType));
            return;
        }
        if (active.emission.writes(builder)) return;
        if (active.emission.starts.size() == MAX_SPANS) {
            reject(new IllegalStateException("Native feature builders exceed the submission capture budget"));
            return;
        }
        active.emission.start(builder, new BuilderStart(draw, appendedVertices, vertexCount(builder), active.builderType));
    }

    /** The current emission writes into the builder that its renderer opened for all submissions of the group. */
    public static void useSharedBuilder() {
        if (!capturing() || active.emission == null || active.shared == null) return;
        var shared = active.shared;
        shared.used = true;
        if (!active.emission.writes(shared.builder)) active.emission.start(shared.builder, new BuilderStart(shared.start.draw(), shared.start.prefix(),
                vertexCount(shared.builder), shared.start.type()));
    }

    public static void endEmission(boolean rendered) {
        if (!capturing()) return;
        Emission emission = active.emission;
        active.emission = null;
        if (emission == null || !rendered) return;
        try {
            for (int i = 0; i < emission.starts.size(); i++) {
                var start = emission.starts.get(i);
                boolean lines = start.type != null && Pipelines.of(start.type).getPrimitiveTopology() == PrimitiveTopology.LINES;
                int begin = lines ? finishedLines(start.vertices) : start.vertices, end = vertexCount(emission.builders.get(i));
                int count = (lines ? finishedLines(end) : end) - begin;
                require(count >= 0, "Native vertex builder count regressed");
                if (count == 0) continue;
                require(!active.full(active.spanCount, MAX_SPANS), "Native feature spans exceed the frame capture budget");
                int first = Math.addExact(start.prefix, begin);
                if (start.type != null) {
                    var previous = active.shadowTypes.putIfAbsent(start.draw, start.type);
                    require(previous == null || previous.equals(start.type), "Staged End shadow draw changed its render type");
                }
                active.draws.computeIfAbsent(start.draw, ignored -> new ArrayList<>()).add(new Span(first, count, emission.submit));
                active.spanCount++;
            }
        } catch (RuntimeException failure) {
            reject(failure);
        }
    }

    /** The game stores both ends of a line twice, the last copy only when the next vertex begins. */
    static int finishedLines(int vertices) { return vertices + 3 & ~3; }

    public static void transform(GpuBufferSlice slice, Matrix4f modelView, Matrix4f textureMatrix) {
        if (!capturing()) return;
        try {
            require(!active.full(active.transforms.size(), MAX_NATIVE_DRAWS), "Native feature transforms exceed the frame capture budget");
            active.transforms.put(slice, new Transform(words(modelView.get(new float[16])), words(textureMatrix.get(new float[16]))));
        } catch (RuntimeException failure) {
            reject(failure);
        }
    }

    private static int vertexCount(BufferBuilder builder) {
        return ((BuilderVertices) builder).unifiedRenderer$featureVertexCount();
    }

    private static List<Float> words(float[] values) {
        var words = new ArrayList<Float>(values.length);
        for (float value : values) {
            require(Float.isFinite(value), "Non-finite native feature transform");
            words.add(value);
        }
        return List.copyOf(words);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }

    private static void reject(RuntimeException failure) {
        active = null;
        rejection = failure.getMessage() == null ? failure.toString() : failure.getMessage();
    }
}
