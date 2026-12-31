package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Textures;
import dev.unifiedrenderer.settings.Places;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.SpirvReflection;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.integration.rays.ReflectionCells;
import dev.unifiedrenderer.integration.scene.LegacyTerrainPosition;
import dev.unifiedrenderer.integration.scene.QuadGroups;
import dev.unifiedrenderer.integration.scene.ResidentTerrainLayout;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs.MeshBinding;
import dev.unifiedrenderer.integration.scene.TerrainDrawUniforms;
import dev.unifiedrenderer.integration.scene.TerrainMeshInputs.Layer;
import dev.unifiedrenderer.profiling.FrameTimeline;
import dev.unifiedrenderer.resources.FrameChunks;
import dev.unifiedrenderer.resources.PagedGeometryArena;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.TerrainMotion;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.SectionPos;
import net.minecraft.data.AtlasIds;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferCopy;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkMemoryBarrier;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Terrain that stays in GPU memory. A section mesh is uploaded once per rebuild; a frame then only writes
 * one small row per drawn section and one indirect command per draw, whatever the amount of geometry.
 *
 * <p>Ownership: a section's ranges live until its vanilla mesh is closed or replaced, and are reused only after the game
 * has finished every submission that could read them. All calls belong to the render thread.
 */
final class ResidentTerrain implements AutoCloseable {
    /** Vertex binding of the per-section rows; 1 is the constant-color binding of other passes. */
    static final int INSTANCE_BINDING = 2;
    private static final int COMMAND_BYTES = 5 * Integer.BYTES;
    private static final long STAGING_BYTES = 4L << 20;
    private static final int STAGING_IDLE_FRAMES = 240;
    /**
     * Enough for two in each frame that the GPU has not finished. A chunk border needs the second one, and when it was made
     * only then, the driver took a new block of memory for it and the GPU stood still for 20 to 70 ms.
     */
    private static final int STAGING_CHUNKS = 8;
    /** How long a frame stores new sections, and one that the game still draws. The rest follows in the next frames; replacements are never delayed. */
    private static final long FRAME_NANOS = 2_000_000, STORE_NANOS = 6_000_000, FAR_NANOS = 1_000_000;
    /** How much terrain a frame moves onto a full card, and as much off it. About a millisecond of the bus each. */
    private static final long MOVE_BYTES = 8L << 20;
    /** How many of the longest unused sections are found with one look at all of them. */
    private static final int LEAVING_SECTIONS = 256;
    /** A section that was drawn this recently stays on the card. */
    private static final int IDLE_UPDATES = 20;
    private static final int LOOKS_AT_MEMORY = 64;
    /** How often terrain in storage is asked whether it is needed soon, and what may go there looked for. */
    private static final int LOOKS_AT_STORAGE = 16;
    /** Unused for this long, about a second, terrain out of reach may go to storage; at most this many sections are on their way. */
    private static final int LONG_IDLE_UPDATES = 60, MOVING_SECTIONS = 256;
    /** New terrain waits this long for room that storage makes, about two seconds; then the game draws. */
    private static final int WAITS_FOR_ROOM = 90;

    /** Leaves out the faces of a section that point away from the camera. */
    private static final boolean FACE_CULLING = Boolean.parseBoolean(System.getProperty("unifiedrenderer.faceCulling", "true"));

    private static final Layer[] LAYERS = Layer.values();
    private static final byte[] NO_BOXES = {};
    private static final List<PagedGeometryArena.Slot<VulkanGpuBuffer>> NO_SLOTS = java.util.Collections.nCopies(LAYERS.length, null);

    /** One mesh in GPU memory; its ranges by layer, null for a layer without geometry. */
    private static final class Section {
        final ResidentTerrain store;
        final MeshBinding binding;
        final List<PagedGeometryArena.Slot<VulkanGpuBuffer>> shadow, scene;
        /** The update that stored this section or moved it, the last one that drew it at all and the last one that saw it in the main view. */
        long placed, used, seen;
        final boolean onCard;
        /** The frame that gave this section its {@link #row}, and the draw list that has it already. */
        long rowFrame = -1, listed = -1;
        int row;
        final SectionDraw[] shadowDraws, sceneDraws;
        /** The copy in storage that is being written while this section can still be drawn. */
        TerrainStorage.Copy written;
        /** Out of reach of every view, as of the last look: {@link TerrainReach}. */
        boolean hidden;
        /** The blocks of the same mesh that reflections search; null where the pack does not. */
        ReflectionCells.Section cells;
        /** Not null when only storage has the vertices. Then this section has no ranges and cannot be drawn. */
        Away away;

        Section(ResidentTerrain store, MeshBinding binding, List<PagedGeometryArena.Slot<VulkanGpuBuffer>> shadow, List<PagedGeometryArena.Slot<VulkanGpuBuffer>> scene) {
            this.store = store;
            this.binding = binding;
            this.shadow = shadow;
            this.scene = scene;
            onCard = everySlot(TerrainPages::onCard);
            shadowDraws = draws(shadow, false);
            sceneDraws = draws(scene, true);
        }

        private boolean everySlot(Predicate<PagedGeometryArena.Slot<VulkanGpuBuffer>> test) {
            for (var slot : shadow) if (slot != null && !test.test(slot)) return false;
            for (var slot : scene) if (slot != null && !test.test(slot)) return false;
            return true;
        }

        private List<PagedGeometryArena.Slot<VulkanGpuBuffer>> distinct() {
            var result = new ArrayList<PagedGeometryArena.Slot<VulkanGpuBuffer>>();
            slots(shadow, scene, result);
            return result;
        }

        private SectionDraw[] draws(List<PagedGeometryArena.Slot<VulkanGpuBuffer>> slots, boolean grouped) {
            var result = new SectionDraw[slots.size()];
            for (int layer = 0; layer < result.length; layer++) {
                var slot = slots.get(layer);
                if (slot != null) result[layer] = new SectionDraw(this, slot.storage(),
                        Math.toIntExact(slot.first() * ResidentTerrainLayout.VERTICES_PER_QUAD), grouped ? binding.shadowMesh().sceneQuadCount(LAYERS[layer])
                        : binding.shadowMesh().quadCount(LAYERS[layer]), grouped ? binding.shadowMesh().sceneGroups(LAYERS[layer]) : null);
            }
            return result;
        }
    }
    /** What brings a section back from storage. */
    private static final class Away {
        final TerrainStorage.Copy copy;
        /** By layer, 0 for none; the scene ranges only of layers that do not share the shadow's. */
        final long[] shadow = new long[LAYERS.length], scene = new long[LAYERS.length];
        /** The ranges that it is being read into, or null. */
        List<PagedGeometryArena.Slot<VulkanGpuBuffer>> into;

        Away(Section section, TerrainStorage.Copy copy) {
            this.copy = copy;
            for (int layer = 0; layer < LAYERS.length; layer++) {
                var casting = section.shadow.get(layer);
                var seen = section.scene.get(layer);
                shadow[layer] = casting == null ? 0 : casting.count();
                scene[layer] = seen == null ? 0 : seen == casting ? -1 : seen.count();
            }
        }
    }
    /** The indirect commands of a frame; the storage stays for the next one. */
    private static final class Commands {
        private static final int WORDS = 3;
        private int[] words = new int[WORDS * TerrainMeshShader.COMMAND_WORDS * 1024];
        private int count, largest;

        void clear() { count = largest = 0; }

        void add(SectionDraw draw, int firstQuad, int quads) {
            int at = count++ * WORDS;
            if (at == words.length) words = Arrays.copyOf(words, at * 2);
            words[at] = quads * ResidentTerrainLayout.INDICES_PER_QUAD;
            words[at + 1] = draw.baseVertex() + firstQuad * ResidentTerrainLayout.VERTICES_PER_QUAD;
            words[at + 2] = draw.row();
            largest = Math.max(largest, quads);
        }

        /** For {@link TerrainMeshes}: whole clusters, a limited number of them for each task shader. */
        void addTasks(SectionDraw draw, int firstQuad, int quads) {
            int base = draw.baseVertex() / ResidentTerrainLayout.VERTICES_PER_QUAD, from = base + firstQuad;
            int boxes = (base + draw.quads()) * (ResidentTerrainLayout.QUAD_BYTES / TerrainMeshShader.BOX_BYTES);
            for (int end = from + quads; from < end; from += TerrainMeshShader.COMMAND_QUADS) {
                int at = count++ * TerrainMeshShader.COMMAND_WORDS;
                if (at == words.length) words = Arrays.copyOf(words, at * 2);
                words[at] = from;
                words[at + 1] = Math.min(end - from, TerrainMeshShader.COMMAND_QUADS);
                words[at + 2] = draw.row();
                words[at + 3] = boxes + (from - base) / TerrainMeshShader.CLUSTER_QUADS;
            }
        }

        void writeTasks(ByteBuffer target) { target.asIntBuffer().put(words, 0, count * TerrainMeshShader.COMMAND_WORDS); }

        void write(ByteBuffer target) {
            for (int at = 0; at < count * WORDS; at += WORDS)
                target.putInt(words[at]).putInt(1).putInt(0).putInt(words[at + 1]).putInt(words[at + 2]);
        }
    }
    /** What a draw list needs from one page, while the list is made. */
    private static final class PageDraws {
        VulkanGpuBuffer vertices;
        final List<SectionDraw> draws = new ArrayList<>();
    }
    /** One layer of a section, made once when it is uploaded. Only its row belongs to the current frame. */
    record SectionDraw(Section section, VulkanGpuBuffer vertices, int baseVertex, int quads, QuadGroups groups) {
        MeshBinding binding() { return section.binding; }
        int row() { return section.row; }
    }
    /** Draws in section order. Filled again for each frame. */
    static final class DrawList {
        private final List<SectionDraw> draws = new ArrayList<>();
        /** Consecutive commands that read one page: the page, the first command and how many. */
        private VulkanGpuBuffer[] runPages = new VulkanGpuBuffer[64];
        private int[] runCommands = new int[2 * 64];
        private int runs, indexCount;

        List<SectionDraw> draws() { return draws; }
        int indexCount() { return indexCount; }

        private void run(VulkanGpuBuffer page, int first, int end) {
            if (first == end) return;
            if (runs == runPages.length) {
                runPages = Arrays.copyOf(runPages, runs * 2);
                runCommands = Arrays.copyOf(runCommands, runs * 4);
            }
            runPages[runs] = page;
            runCommands[runs * 2] = first;
            runCommands[runs * 2 + 1] = end - first;
            runs++;
        }
    }

    /** Everything the passes of one frame draw. Valid only while that frame is recorded. */
    final class Frame {
        private final Map<Layer, DrawList> shadow = new EnumMap<>(Layer.class), scene = new EnumMap<>(Layer.class);
        private FrameMemory.Slice rows, commands, tasks;
        /** The terrain beyond, or null. */
        private Frame beyond;

        private Frame() {
            for (var layer : LAYERS) {
                shadow.put(layer, new DrawList());
                scene.put(layer, new DrawList());
            }
        }

        DrawList shadow(Layer layer) { return shadow.get(layer); }
        /** Water has no indirect commands: it is drawn with the game's sorted index buffers. */
        DrawList scene(Layer layer) { return scene.get(layer); }

        void beyond(Frame far) { beyond = far; }

        /** Draws an opaque layer of the main view, from the camera into the distance. */
        void drawScene(VkCommandBuffer target, MemoryStack stack, Layer layer) {
            draw(target, stack, scene(layer));
            if (beyond != null) beyond.draw(target, stack, beyond.scene(layer));
        }

        /** The water beyond that of the game's sections. */
        void drawFarWater(VkCommandBuffer target, MemoryStack stack) { if (beyond != null) beyond.draw(target, stack, beyond.scene(Layer.TRANSLUCENT)); }
        boolean hasFarWater() { return beyond != null && beyond.scene(Layer.TRANSLUCENT).runs != 0; }

        void bindRows(VkCommandBuffer target, MemoryStack stack) {
            vkCmdBindVertexBuffers(target, INSTANCE_BINDING, stack.longs(rows.handle()), stack.longs(rows.offset()));
        }

        /** Draws opaque layers of the main view with the mesh pipeline that the caller has bound. */
        void drawMeshes(TerrainMeshes meshes, VkCommandBuffer target, long pipelineLayout, DrawList list, TerrainMeshes.View view, int mode) {
            for (int run = 0; run < list.runs; run++)
                meshes.draw(target, pipelineLayout, list.runPages[run], view, mode, list.runCommands[run * 2], list.runCommands[run * 2 + 1]);
        }

        /** Whether it is known how far the shader moves corners, so that clusters can be left out. */
        boolean cullable() { return motion.known() && motion.tilt() != Float.POSITIVE_INFINITY; }

        /** @param clip the matrix from a section row's place to the picture, by columns */
        TerrainMeshes.View view(float[] clip, int width, int height) {
            var slice = memory.allocate(TerrainMeshShader.VIEW_BYTES, 256);
            var data = memory.data(slice);
            for (float value : clip) data.putFloat(value);
            // Lava rises by up to 0.11 blocks; plants and leaves move by less than half of the slope they can reach.
            data.putInt(width).putInt(height).putFloat(0.12f + motion.tilt() / 2).putInt((int) (frames & 32767)).putInt((int) (frames - 1 & 32767));
            return new TerrainMeshes.View(rows, tasks, slice);
        }

        /** Draws {@code list} inside the caller's rendering scope, pipeline and descriptor set. */
        void draw(VkCommandBuffer target, MemoryStack stack, DrawList list) {
            if (list.runs == 0) return;
            bindRows(target, stack);
            vkCmdBindIndexBuffer(target, boundIndices.vkBuffer(), 0, VK_INDEX_TYPE_UINT32);
            var vertices = stack.mallocLong(1);
            var offset = stack.longs(0);
            for (int run = 0; run < list.runs; run++) {
                vkCmdBindVertexBuffers(target, 0, vertices.put(0, list.runPages[run].vkBuffer()), offset);
                vkCmdDrawIndexedIndirect(target, commands.handle(), commands.offset() + (long) list.runCommands[run * 2] * COMMAND_BYTES,
                        list.runCommands[run * 2 + 1], COMMAND_BYTES);
            }
        }
    }

    private final com.mojang.renderpearl.api.device.GpuDevice frontend = RenderSystem.getDevice();
    private final VulkanCommandEncoder encoder = RendererDiagnostics.borrowedVulkanDevice().createCommandEncoder();
    /** Null as long as no renderer draws from here. */
    private FrameMemory memory;
    /** What the pack that draws does with the vertices. */
    private TerrainMotion motion = TerrainMotion.UNKNOWN;
    private final boolean capture;
    /** Whether this is terrain beyond the game's own. It never delays a frame, casts no shadows and may stay away when memory is full. */
    private final boolean far;
    /** Whether a mesh of far terrain was closed since the last update. */
    private boolean left;
    private final TerrainPages pages = new TerrainPages(GpuBuffer.USAGE_VERTEX | GpuBuffer.USAGE_COPY_DST | (Offload.ENABLED ? GpuBuffer.USAGE_COPY_SRC : 0),
            (usage, bytes) -> buffer("terrain page", usage, bytes), this::keptFree);
    private final FrameChunks<VulkanGpuBuffer> staging = new FrameChunks<>(STAGING_BYTES, STAGING_IDLE_FRAMES,
            bytes -> buffer("terrain staging", GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_COPY_SRC, bytes), VulkanGpuBuffer::close);
    private final Long2ObjectOpenHashMap<Section> sections = new Long2ObjectOpenHashMap<>();
    /** What the current frame draws; kept only to reuse their storage. */
    private final List<Section> visibleSections = new ArrayList<>(), casterSections = new ArrayList<>(), rows = new ArrayList<>();
    private final Commands commands = new Commands(), tasks = new Commands();
    private final List<PageDraws> pageDraws = new ArrayList<>();
    private int pagesUsed, runCount;
    /** Null as long as the computer has memory. */
    private TerrainStorage storage;
    private boolean storageAsked, makingRoom;
    /** Whether the computer has nearly no memory left. Then hidden terrain leaves the card first, and memory for storage. */
    private boolean tight;
    /** Whether so much is free again that also terrain out of view comes back. */
    private boolean cardHasRoom, computerHasRoom;
    private final List<Section> returning = new ArrayList<>();
    /** The last update in which all terrain found room. */
    private long roomy;
    /** Sections that are only in storage, and those whose vertices are being written or read, which includes retired ones. */
    private final List<Section> away = new ArrayList<>(), copying = new ArrayList<>();
    private int nextAway;
    /** Meshes that are not drawn yet but will be soon. */
    private List<MeshBinding> expected = List.of();
    private final List<Section> expectedSections = new ArrayList<>();
    private long storedSections, loadedSections, lateSections, peakStored;
    /** Sections on the card that can go, the one unused for the shortest time first. Only while something waits for their place. */
    private final PriorityQueue<Section> idle = new PriorityQueue<>((a, b) -> a.hidden != b.hidden ? (a.hidden ? 1 : -1) : Long.compare(b.used, a.used));
    private boolean crowded;
    /** What this frame may still move. */
    private long moving;
    private final Frame frame = new Frame();
    /** Ranges replaced or dropped since the last retirement was handed to the game's submission timeline. */
    private final List<PagedGeometryArena.Slot<VulkanGpuBuffer>> retiring = new ArrayList<>();
    /** Ranges the GPU has finished with; freed outside the game's destruction callback because that can release a page. */
    private final List<PagedGeometryArena.Slot<VulkanGpuBuffer>> reusable = new ArrayList<>();
    private final QuadIndices quadIndices = new QuadIndices();
    private VulkanGpuBuffer boundIndices;
    private long lists;
    /** Of the main view in the current frame, without water. */
    private int facesListed, facesDrawn;
    /** Whether a frame was drawn since {@link #use}. */
    private boolean drawn;
    private boolean overBudget, noRoom, full, closed;
    /** Null while no pack searches blocks for its reflections. */
    private ReflectionCells cells;
    // Totals for receipts.
    private long uploads, uploadedBytes, retirements, frames, framesWaiting, duplicates, updates, movedOnto, movedOff;
    private int waiting, maxWaiting;

    /** The world needs more memory than terrain may take; the game has to draw it. */
    static final class BudgetExceeded extends RuntimeException {
        BudgetExceeded(String message) { super(message); }
    }

    /**
     * @param capture uploads every section in the frame that asks for it and keeps the source vertices for the capture;
     *                otherwise new sections are spread over frames and their CPU copy is dropped once uploaded
     */
    ResidentTerrain(boolean capture) { this(capture, false); }

    private long keptFree() { return far ? VideoRoom.FAR_KEEPS_FREE : memory != null ? 0 : VideoMemory.RENDERER_BYTES; }

    /** Stores these with what the next frame has time for. */
    void expect(List<MeshBinding> meshes) { expected = meshes; }

    /** Whether something expected found no room. */
    boolean full() { return full; }

    /** Some meshes of far terrain are closed. */
    void left() { left = true; }

    ResidentTerrain(boolean capture, boolean far) {
        this.capture = capture;
        this.far = far;
        staging.reserve(STAGING_CHUNKS);
    }

    /** @param memory of the renderer that draws from now on, or null when it goes and this terrain waits for the next one */
    void use(FrameMemory memory, TerrainMotion motion) {
        this.memory = memory;
        drawn = false;
        this.motion = FACE_CULLING ? motion : TerrainMotion.UNKNOWN;
    }

    /**
     * Takes sections before a renderer draws them, so that a whole world never waits in the heap. What finds no room beside
     * the coming renderer stays there; whether it fits shows the first {@link #prepare}.
     *
     * @return whether nothing is left that another call would store
     */
    boolean store(List<MeshBinding> visible, List<MeshBinding> casters) {
        require(!closed && !drawn, "Terrain is drawn already");
        update(visible, casters, STORE_NANOS);
        return waiting == 0 || overBudget;
    }

    /** On the card. */
    long bytes() { return pages.cardBytes(); }

    /**
     * Uploads what is new, frees what is gone and builds this frame's draws.
     *
     * @param casters sections of the shadow pass, in draw order
     * @param casts   which layers of a caster are drawn
     * @param visible sections of the main view, in draw order
     */
    Frame prepare(MinecraftFrameInputs.Snapshot snapshot, List<MeshBinding> casters, BiPredicate<Layer, MeshBinding> casts,
                  List<MeshBinding> visible) {
        require(!closed && memory != null, "Resident terrain is retired");
        long start = System.nanoTime();
        // A world with holes must not reach the screen, so the first frame stores everything.
        update(visible, casters, far ? FAR_NANOS : drawn ? FRAME_NANOS : Long.MAX_VALUE);
        FrameTimeline.since(start, "cpu part: terrain stored");
        start = System.nanoTime();
        drawn = true;
        if (overBudget && !capture && !far) throw new BudgetExceeded("The terrain does not fit: it has " + (bytes() >> 20)
                + " MB and " + waiting + " more sections to store" + (VideoMemory.known() ? "; the game uses " + VideoMemory.describe() : ""));

        rows.clear();
        commands.clear();
        tasks.clear();
        facesListed = facesDrawn = runCount = 0;
        for (var layer : LAYERS) {
            list(frame.shadow(layer), casterSections, layer, casts, null, true);
            list(frame.scene(layer), visibleSections, layer, MeshReady.INSTANCE, snapshot, far || layer != Layer.TRANSLUCENT);
        }
        if (!far) FrameTimeline.add(FrameTimeline.row(), "terrain faces", facesListed);
        FrameTimeline.add(FrameTimeline.row(), "terrain faces drawn", facesDrawn);
        FrameTimeline.add(FrameTimeline.row(), "terrain commands", commands.count + tasks.count);
        FrameTimeline.add(FrameTimeline.row(), "terrain draw calls", runCount);
        frame.rows = memory.allocate((rows.size() + 1L) * ResidentTerrainLayout.INSTANCE_STRIDE, 256);
        var rowData = memory.data(frame.rows);
        ResidentTerrainLayout.identity(rowData);
        var camera = LegacyTerrainPosition.camera(snapshot.cameraX(), snapshot.cameraY(), snapshot.cameraZ());
        var atlas = Textures.view(Minecraft.getInstance().getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS));
        float shrinkX = TerrainDrawUniforms.textureShrink(atlas.getWidth(0)), shrinkY = TerrainDrawUniforms.textureShrink(atlas.getHeight(0));
        for (var section : rows) {
            var at = section.binding.generation();
            ResidentTerrainLayout.instance(rowData, at.sectionX(), at.sectionY(), at.sectionZ(), section.binding.shift(), camera, 1f, shrinkX, shrinkY);
        }
        if (commands.count != 0) {
            boundIndices = quadIndices.holding(Math.max(8192, commands.largest) * ResidentTerrainLayout.INDICES_PER_QUAD);
            frame.commands = memory.allocate((long) commands.count * COMMAND_BYTES, 16);
            commands.write(memory.data(frame.commands));
        }
        if (tasks.count != 0) {
            frame.tasks = memory.allocate((long) tasks.count * TerrainMeshShader.COMMAND_WORDS * Integer.BYTES, 256);
            tasks.writeTasks(memory.data(frame.tasks));
        }
        FrameTimeline.since(start, "cpu part: terrain listed");
        if (FrameTimeline.ENABLED) {
            FrameTimeline.add(FrameTimeline.row(), "video memory MB", VideoMemory.read().usedBytes() / 1048576.0);
            FrameTimeline.add(FrameTimeline.row(), "pipelines made so far", SettledPipeline.count() + EarlyPipeline.count());
        }
        frames++;
        if (waiting != 0) framesWaiting++;
        maxWaiting = Math.max(maxWaiting, waiting);
        return frame;
    }

    /** After a {@link #prepare} that nothing was drawn from: the next frame is still the first one. */
    void undrawn() { drawn = false; }

    private void update(List<MeshBinding> visible, List<MeshBinding> casters, long nanos) {
        RenderSystem.assertOnRenderThread();
        reusable.forEach(pages::free);
        reusable.clear();
        updates++;
        if (Offload.ENABLED && updates % LOOKS_AT_MEMORY == 0) {
            pages.fit(VideoMemory.excess() > 0);
            pages.prepare();
            cardHasRoom = VideoMemory.fits(4 * VideoMemory.PAGE_BYTES);
            computerHasRoom = Offload.fits(8 * VideoMemory.PAGE_BYTES, true) && !Offload.tight();
        }
        var leaving = pages.leaving();
        idle.clear();
        returning.clear();
        // There is much more of it, and it changes rarely.
        boolean look = !far || left || leaving != null || crowded || tight || cardHasRoom && updates % LOOKS_AT_STORAGE == 0;
        left = false;
        if (look) for (var all = sections.values().iterator(); all.hasNext();) {
            var section = all.next();
            if (!section.binding.closed()) {
                if (tight && (section.hashCode() & LOOKS_AT_STORAGE - 1) == updates % LOOKS_AT_STORAGE) hide(section);
                if (cardHasRoom && !section.onCard && (section.hashCode() & LOOKS_AT_STORAGE - 1) == updates % LOOKS_AT_STORAGE) returning.add(section);
                if (leaving != null || crowded || tight && section.hidden) offer(section, leaving);
                continue;
            }
            retire(section);
            all.remove();
        }
        if (TerrainStorage.ENABLED && !capture) store();
        waiting = 0;
        overBudget = noRoom = false;
        try (var upload = new Upload(nanos)) {
            admit(visible, upload, visibleSections);
            admit(casters, upload, casterSections);
            if (!expected.isEmpty()) {
                int before = waiting;
                boolean room = noRoom;
                admit(expected, upload, expectedSections);
                expected = List.of();
                expectedSections.clear();
                // The frame is complete without them.
                full = noRoom;
                waiting = before;
                noRoom = room;
            } else full = false;
            if (!noRoom) roomy = updates;
            overBudget = noRoom && (!makingRoom || updates - roomy > WAITS_FOR_ROOM);
            for (var section : visibleSections) section.seen = updates;
            if (leaving != null || pages.offloads()) balance(upload, leaving);
            else crowded = false;
            if (memory != null) FrameTimeline.add(FrameTimeline.row(), "terrain upload MB", upload.bytes / 1048576.0);
        }
        releaseRetired();
    }

    /** Looks after the terrain in storage. Nothing here waits. */
    private void store() {
        for (int i = copying.size() - 1; i >= 0; i--) {
            var section = copying.get(i);
            if (!(section.away != null ? section.away.copy : section.written).finished()) continue;
            copying.set(i, copying.getLast());
            copying.removeLast();
            copied(section);
        }
        // A share of them in each frame. What was loaded, or is gone, leaves the list here too.
        for (int asked = Math.ceilDiv(away.size(), LOOKS_AT_STORAGE); asked > 0; asked--) {
            if (nextAway >= away.size()) nextAway = 0;
            var section = away.get(nextAway);
            if (sections.get(key(section.binding)) == section && !((computerHasRoom || soon(section)) && load(section))) {
                nextAway++;
                continue;
            }
            away.set(nextAway, away.getLast());
            away.removeLast();
        }
        makingRoom = tight && !copying.isEmpty();
        if (updates % LOOKS_AT_STORAGE != 0) return;
        tight = Offload.tight();
        // Without imported memory the CPU cannot reach the pages.
        if (!tight || storageAsked || !pages.offloads() || !HostPage.possible(RendererDiagnostics.borrowedVulkanDevice())) return;
        storageAsked = true;
        storage = TerrainStorage.open(Places.folder().resolve("offload"));
    }

    /** Looks whether anything can show the section soon, and starts to store it if not. */
    private void hide(Section section) {
        if (storage == null || section.away != null || section.written != null) return;
        section.hidden = updates - section.used >= LONG_IDLE_UPDATES && !soon(section);
        // A copy that brought it here is long finished on the GPU.
        if (!section.hidden || copying.size() >= MOVING_SECTIONS || updates - section.placed < LOOKS_AT_MEMORY
                || !section.everySlot(slot -> slot.storage() instanceof HostPage)) return;
        var slots = section.distinct();
        if (slots.isEmpty()) return;
        section.written = storage.write(addresses(slots), bytes(slots));
        if (section.written != null) copying.add(section);
    }

    private static boolean soon(Section section) {
        var at = section.binding.generation();
        return TerrainReach.soon(at.sectionX(), at.sectionY(), at.sectionZ());
    }

    /** The end of a write or a read. */
    private void copied(Section section) {
        boolean current = sections.get(key(section.binding)) == section;
        if (section.away == null) {
            var copy = section.written;
            section.written = null;
            if (!current) slots(section.shadow, section.scene, retiring);
            if (!current || copy.failed() || updates - section.used < LONG_IDLE_UPDATES) {
                storage.drop(copy);
                return;
            }
            var gone = new Section(this, section.binding, NO_SLOTS, NO_SLOTS);
            gone.away = new Away(section, copy);
            slots(section.shadow, section.scene, retiring);
            put(gone, section);
            away.add(gone);
            storedSections++;
            peakStored = Math.max(peakStored, storage.bytes());
            return;
        }
        var from = section.away;
        storage.drop(from.copy);
        if (!current || from.copy.failed()) {
            from.into.forEach(pages::free);
            if (current) {
                // The game builds it again.
                forget(section);
                sections.remove(key(section.binding));
            }
            return;
        }
        var shadow = new ArrayList<PagedGeometryArena.Slot<VulkanGpuBuffer>>();
        var scene = new ArrayList<PagedGeometryArena.Slot<VulkanGpuBuffer>>();
        var next = from.into.iterator();
        for (int layer = 0; layer < LAYERS.length; layer++) {
            shadow.add(from.shadow[layer] == 0 ? null : next.next());
            scene.add(from.scene[layer] == 0 ? null : from.scene[layer] < 0 ? shadow.get(layer) : next.next());
        }
        var back = new Section(this, section.binding, shadow, scene);
        put(back, section);
        back.used = updates;
        loadedSections++;
    }

    /** @return whether the section is on its way */
    private boolean load(Section section) {
        var from = section.away;
        if (from.into != null) return true;
        var into = new ArrayList<PagedGeometryArena.Slot<VulkanGpuBuffer>>();
        for (int layer = 0; layer < LAYERS.length; layer++) for (long quads : new long[]{from.shadow[layer], from.scene[layer]}) {
            if (quads <= 0) continue;
            var slot = pages.allocate(quads, false);
            if (slot == null) {
                into.forEach(pages::free);
                return false;
            }
            into.add(slot);
        }
        from.into = into;
        storage.read(from.copy, addresses(into), bytes(into));
        copying.add(section);
        return true;
    }

    private static long[] addresses(List<PagedGeometryArena.Slot<VulkanGpuBuffer>> slots) {
        return slots.stream().mapToLong(slot -> ((HostPage) slot.storage()).address() + slot.first() * ResidentTerrainLayout.QUAD_BYTES).toArray();
    }

    private static long[] bytes(List<PagedGeometryArena.Slot<VulkanGpuBuffer>> slots) {
        return slots.stream().mapToLong(slot -> slot.count() * ResidentTerrainLayout.QUAD_BYTES).toArray();
    }

    /** The same mesh in another place. */
    private void put(Section section, Section instead) {
        forget(instead);
        section.placed = updates;
        section.used = instead.used;
        section.seen = instead.seen;
        section.cells = instead.cells;
        sections.put(key(section.binding), section);
        section.binding.stored(section);
    }

    /** True when {@code binding} can be drawn although its CPU copy is gone. */
    boolean holds(MeshBinding binding) { return stored(binding) != null; }

    /** Asked for every section of every frame, so the mesh itself knows the answer. */
    private Section stored(MeshBinding binding) { return binding.stored() instanceof Section section && section.store == this ? section : null; }

    private enum MeshReady implements BiPredicate<Layer, MeshBinding> {
        INSTANCE;
        @Override public boolean test(Layer layer, MeshBinding binding) { return binding.sceneLayerReady(layer); }
    }

    /** @param camera of the main view, or null for the shadow pass, which needs every face: the pack fills its light volume with them */
    private void list(DrawList into, List<Section> listed, Layer layer, BiPredicate<Layer, MeshBinding> drawn,
                      MinecraftFrameInputs.Snapshot camera, boolean indirect) {
        var draws = into.draws;
        draws.clear();
        into.runs = 0;
        long list = lists++;
        var commands = camera != null && TerrainMeshes.ENABLED && !far ? tasks : this.commands;
        int indices = 0, collected = 0, ring = 64;
        // Far terrain comes from near to far, but water has to be drawn the other way round.
        boolean reversed = far && layer == Layer.TRANSLUCENT;
        for (int at = 0, count = listed.size(); at < count; at++) {
            var section = listed.get(reversed ? count - 1 - at : at);
            var draw = (camera == null ? section.shadowDraws : section.sceneDraws)[layer.ordinal()];
            if (draw == null || !drawn.test(layer, section.binding)) continue;
            if (section.listed == list) { duplicates++; continue; }
            section.listed = list;
            if (section.rowFrame != frames) {
                section.rowFrame = frames;
                rows.add(section);
                section.row = rows.size(); // Row 0 is the identity.
            }
            if (indirect) {
                // One draw call for each page of a ring. Rings double in size: near terrain still comes first and hides what is behind it.
                boolean full = layer == Layer.TRANSLUCENT ? pagesUsed != 0 && pageDraws.get(0).vertices != draw.vertices() : collected == ring;
                if (full) {
                    commands(into, commands, camera);
                    collected = 0;
                    ring *= 2;
                }
                page(draw.vertices()).draws.add(draw);
                collected++;
            }
            draws.add(draw);
            indices = Math.addExact(indices, draw.quads() * ResidentTerrainLayout.INDICES_PER_QUAD);
        }
        commands(into, commands, camera);
        runCount += into.runs;
        into.indexCount = indices;
    }

    private PageDraws page(VulkanGpuBuffer vertices) {
        for (int i = pagesUsed - 1; i >= 0; i--) if (pageDraws.get(i).vertices == vertices) return pageDraws.get(i);
        if (pagesUsed == pageDraws.size()) pageDraws.add(new PageDraws());
        var page = pageDraws.get(pagesUsed++);
        page.vertices = vertices;
        return page;
    }

    /** Turns the collected draws into commands, one run for each page. */
    private void commands(DrawList into, Commands commands, MinecraftFrameInputs.Snapshot camera) {
        for (int i = 0; i < pagesUsed; i++) {
            var page = pageDraws.get(i);
            int first = commands.count;
            for (int draw = 0; draw < page.draws.size(); draw++) command(page.draws.get(draw), camera);
            into.run(page.vertices, first, commands.count);
            page.vertices = null;
            page.draws.clear();
        }
        pagesUsed = 0;
    }

    /** One command for the whole draw, or one for each stretch of groups that the camera can see. */
    private void command(SectionDraw draw, MinecraftFrameInputs.Snapshot camera) {
        var groups = draw.groups();
        if (camera != null) facesListed += draw.quads();
        if (camera == null || groups == null || !motion.known()) {
            if (camera == null) commands.add(draw, 0, draw.quads());
            else addVisible(draw, 0, draw.quads());
            return;
        }
        var at = draw.binding().generation();
        int visible = groups.visible(camera.cameraX() - (at.sectionX() << 4) - draw.binding().shift(), camera.cameraY() - (at.sectionY() << 4),
                camera.cameraZ() - (at.sectionZ() << 4) - draw.binding().shift(), motion.tilt());
        int first = 0, end = 0;
        for (int group = 0; group < QuadGroups.COUNT; group++) {
            int start = groups.first(group), stop = groups.end(group);
            if (start == stop || (visible & 1 << group) == 0) continue;
            if (TerrainMeshes.ENABLED && !far) {
                // A cluster at the border of two groups belongs to both.
                start -= start % TerrainMeshShader.CLUSTER_QUADS;
                stop = Math.min(draw.quads(), Math.ceilDiv(stop, TerrainMeshShader.CLUSTER_QUADS) * TerrainMeshShader.CLUSTER_QUADS);
            }
            if (start > end) {
                addVisible(draw, first, end - first);
                first = start;
            }
            end = stop;
        }
        addVisible(draw, first, end - first);
    }

    private void addVisible(SectionDraw draw, int first, int quads) {
        if (quads == 0) return;
        facesDrawn += quads;
        if (TerrainMeshes.ENABLED && !far) tasks.addTasks(draw, first, quads);
        else commands.add(draw, first, quads);
    }

    /** Puts the sections of {@code bindings} that are in GPU memory, or get there with this frame, into {@code into}. */
    private void admit(List<MeshBinding> bindings, Upload upload, List<Section> into) {
        into.clear();
        for (var binding : bindings) {
            var section = admit(binding, upload);
            if (section == null) continue;
            section.used = updates;
            section.hidden = false;
            into.add(section);
        }
    }

    private void offer(Section section, VulkanGpuBuffer leaving) {
        if (section.away != null) return;
        if (leaving != null ? section.everySlot(slot -> slot.storage() != leaving) : !section.onCard || updates - section.used < IDLE_UPDATES) return;
        idle.add(section);
        if (idle.size() > LEAVING_SECTIONS) idle.remove();
    }

    /**
     * Brings what this frame draws onto the card, the main view first, and sends away what was not drawn for longest.
     * Until a section has moved it is drawn from where it is, so nothing is ever missing.
     */
    private void balance(Upload upload, VulkanGpuBuffer leaving) {
        long before = movedOnto + movedOff;
        boolean wanted = false;
        if (leaving == null) {
            moving = MOVE_BYTES;
            wanted = !fetch(visibleSections, upload);
            boolean swap = wanted && crowded && idle.isEmpty();
            if (!wanted) wanted = !fetch(casterSections, upload);
            moving = MOVE_BYTES;
            // Only the shadow pass draws these. It reads them once, the main view several times.
            if (swap) for (int at = casterSections.size() - 1; at >= 0 && moving > 0; at--) {
                var section = casterSections.get(at);
                if (section.onCard && section.seen != updates && !move(section, upload, false)) break;
            }
        } else moving = MOVE_BYTES;
        if (tight) for (var section : idle) if (section.hidden && (moving <= 0 || !move(section, upload, false))) break;
        if (leaving != null || wanted) for (var section : idle) if (moving <= 0 || !move(section, upload, false)) break;
        for (var section : returning) if (moving <= 0 || !move(section, upload, true)) break;
        crowded = wanted;
        if (movedOnto + movedOff == before) return;
        visibleSections.replaceAll(section -> stored(section.binding));
        casterSections.replaceAll(section -> stored(section.binding));
    }

    /** @return false when something found no room on the card */
    private boolean fetch(List<Section> drawn, Upload upload) {
        for (var section : drawn) {
            if (moving <= 0) return true;
            if (!section.onCard && !move(section, upload, true)) return false;
        }
        return true;
    }

    /** With this frame's copies. @return false without room */
    private boolean move(Section section, Upload upload, boolean ontoCard) {
        // Its vertices are on their way with this frame already, or are being copied to storage, or this frame has a newer mesh.
        if (section.placed == updates || section.written != null || stored(section.binding) != section) return true;
        var shadow = new ArrayList<>(section.shadow);
        var scene = new ArrayList<>(section.scene);
        var from = new ArrayList<PagedGeometryArena.Slot<VulkanGpuBuffer>>();
        var to = new ArrayList<PagedGeometryArena.Slot<VulkanGpuBuffer>>();
        for (int layer = 0; layer < LAYERS.length; layer++) {
            boolean shared = shadow.get(layer) == scene.get(layer);
            for (var slots : shared ? List.of(shadow) : List.of(shadow, scene)) {
                var slot = slots.get(layer);
                if (slot == null || TerrainPages.onCard(slot) == ontoCard) continue;
                var target = pages.allocate(slot.count(), ontoCard);
                if (target == null) {
                    to.forEach(pages::free);
                    return false;
                }
                from.add(slot);
                to.add(target);
                slots.set(layer, target);
            }
            if (shared) scene.set(layer, shadow.get(layer));
        }
        long bytes = 0;
        for (int i = 0; i < from.size(); i++) bytes += upload.move(from.get(i), to.get(i));
        retiring.addAll(from);
        put(new Section(this, section.binding, shadow, scene), section);
        if (ontoCard) movedOnto += bytes;
        else movedOff += bytes;
        moving -= bytes;
        return true;
    }

    private Section admit(MeshBinding binding, Upload upload) {
        var known = stored(binding);
        if (known != null) {
            if (known.away == null) return known;
            // Needed before it was foreseen. It is missing until it is read, like a section that the game has yet to build.
            if (known.away.into == null) {
                lateSections++;
                if (!load(known)) noRoom = true;
            }
            waiting++;
            return null;
        }
        long key = key(binding);
        var previous = sections.get(key);
        // Before the first frame nothing more is tried once the memory is full.
        if (previous == null && !capture && (noRoom && (far || upload.nanos == STORE_NANOS) || upload.full())) { waiting++; return null; }
        var mesh = binding.shadowMesh();
        var shadow = new ArrayList<PagedGeometryArena.Slot<VulkanGpuBuffer>>(LAYERS.length);
        var scene = new ArrayList<PagedGeometryArena.Slot<VulkanGpuBuffer>>(LAYERS.length);
        for (var layer : LAYERS) {
            var casting = mesh.quadCount(layer) == 0 ? null : upload.add(mesh.vertices(layer), mesh.sharesScene(layer) ? mesh.sceneBoxes(layer) : NO_BOXES);
            boolean stored = mesh.quadCount(layer) == 0 || casting != null;
            shadow.add(casting);
            var seen = !stored || mesh.sceneQuadCount(layer) == 0 ? null : mesh.sharesScene(layer) ? casting : upload.add(mesh.sceneVertices(layer), mesh.sceneBoxes(layer));
            stored &= mesh.sceneQuadCount(layer) == 0 || seen != null;
            scene.add(seen);
            if (stored) continue;
            // Not resident yet, so nothing recorded reads these ranges except this frame's copies.
            slots(shadow, scene, retiring);
            waiting++;
            noRoom = true;
            return null;
        }
        if (previous != null) retire(previous);
        var section = new Section(this, binding, shadow, scene);
        section.placed = updates;
        if (mesh.reflectionGrid().known()) {
            var grid = mesh.reflectionGrid();
            if (cells == null) cells = new ReflectionCells(RendererDiagnostics.borrowedVulkanDevice().vkDevice(), encoder,
                    // The property lets a test meet a full card.
                    bytes -> !Boolean.getBoolean("unifiedrenderer.test.noRoomForRays") && VideoMemory.fits(bytes));
            cells.reach(grid.reach, grid.reachUp);
            var at = binding.generation();
            section.cells = cells.add(at.sectionX() << 4, at.sectionY() << 4, at.sectionZ() << 4, mesh.cells());
        }
        sections.put(key, section);
        binding.stored(section);
        uploads++;
        if (!capture) mesh.releaseVertices();
        return section;
    }

    private void retire(Section section) {
        retirements++;
        forget(section);
        if (section.cells != null) cells.remove(section.cells);
        // While its vertices are copied they stay: the end of that sees that nobody needs them.
        if (section.written != null) return;
        if (section.away == null) slots(section.shadow, section.scene, retiring);
        else if (section.away.into == null) storage.drop(section.away.copy);
    }

    /** The mesh may already belong to a newer store. */
    private static void forget(Section section) { if (section.binding.stored() == section) section.binding.stored(null); }

    private static void slots(List<PagedGeometryArena.Slot<VulkanGpuBuffer>> shadow, List<PagedGeometryArena.Slot<VulkanGpuBuffer>> scene,
                              List<PagedGeometryArena.Slot<VulkanGpuBuffer>> into) {
        for (int layer = 0; layer < shadow.size(); layer++) {
            var casting = shadow.get(layer);
            var seen = scene.get(layer);
            if (casting != null) into.add(casting);
            if (seen != null && seen != casting) into.add(seen);
        }
    }

    private void releaseRetired() {
        if (retiring.isEmpty()) return;
        var slots = List.copyOf(retiring);
        retiring.clear();
        // Runs on the render thread once the game has finished every submission recorded so far.
        encoder.queueForDestroy(() -> { if (!closed) reusable.addAll(slots); });
    }

    /** After {@link #prepare}: the blocks that reflections search, or null. Without them the pack searches itself, so a failure costs no picture. */
    ReflectionCells reflected(MinecraftFrameInputs.Snapshot camera) {
        if (cells == null) return null;
        cells.record((int) Math.floor(camera.cameraX()), (int) Math.floor(camera.cameraY()), (int) Math.floor(camera.cameraZ()));
        return cells;
    }

    private static long key(MeshBinding binding) {
        var at = binding.generation();
        // Far terrain of both kinds can be here for the same place while one takes over from the other.
        return SectionPos.asLong(at.sectionX(), at.sectionY() + (binding.placement() == null ? 0 : binding.placement().kind() << 10), at.sectionZ());
    }

    /**
     * Copies new vertices into their pages. They pass through staging buffers that later frames use again: making and
     * destroying buffers of this size costs a frame up to 40 ms.
     */
    private final class Upload implements AutoCloseable {
        /** {@code offset} in bytes of the source. */
        private record Copy(long source, long offset, PagedGeometryArena.Slot<VulkanGpuBuffer> slot) {}

        private final List<Copy> copies = new ArrayList<>();
        private final Map<VulkanGpuBuffer, GpuBufferSlice.MappedView> mapped = new IdentityHashMap<>();
        private final long start = System.nanoTime(), nanos;
        private long bytes;
        private boolean movedOffCard;

        /** @param nanos for new sections */
        Upload(long nanos) { this.nanos = nanos; }

        /** At least one section gets in, however slow the computer is. */
        boolean full() { return bytes != 0 && System.nanoTime() - start >= nanos; }

        /** Null when terrain memory is full. @param boxes of the clusters; they go behind the quads */
        PagedGeometryArena.Slot<VulkanGpuBuffer> add(ByteBuffer packed, byte[] boxes) {
            int quads = packed.remaining() / ResidentTerrainLayout.QUAD_BYTES + Math.ceilDiv(boxes.length, ResidentTerrainLayout.QUAD_BYTES);
            int size = quads * ResidentTerrainLayout.QUAD_BYTES;
            var slot = pages.allocate(quads);
            if (slot == null) return null;
            var range = staging.allocate(size, 16);
            int at = Math.toIntExact(range.offset());
            mapped.computeIfAbsent(range.storage(), buffer -> buffer.map(false, true)).data().slice(at, size).put(packed).put(boxes);
            copies.add(new Copy(range.storage().vkBuffer(), at, slot));
            bytes += size;
            uploadedBytes += size;
            return slot;
        }

        /** Neither range is part of another copy of this frame. @return the bytes */
        long move(PagedGeometryArena.Slot<VulkanGpuBuffer> from, PagedGeometryArena.Slot<VulkanGpuBuffer> to) {
            copies.add(new Copy(from.storage().vkBuffer(), from.first() * ResidentTerrainLayout.QUAD_BYTES, to));
            movedOffCard |= !TerrainPages.onCard(to);
            return from.count() * ResidentTerrainLayout.QUAD_BYTES;
        }

        @Override public void close() {
            mapped.values().forEach(GpuBufferSlice.MappedView::close);
            if (!copies.isEmpty()) copy();
            var finished = staging.endFrame();
            if (!finished.isEmpty()) encoder.queueForDestroy(() -> staging.recycle(finished));
        }

        private void copy() {
            var commands = encoder.allocateAndBeginTransientCommandBuffer();
            try (var stack = MemoryStack.stackPush()) {
                VulkanCommandEncoder.memoryBarrier(commands, stack);
                var region = VkBufferCopy.calloc(1, stack);
                for (var copy : copies) {
                    region.get(0).srcOffset(copy.offset()).dstOffset(copy.slot().first() * ResidentTerrainLayout.QUAD_BYTES)
                            .size(copy.slot().count() * ResidentTerrainLayout.QUAD_BYTES);
                    vkCmdCopyBuffer(commands, copy.source(), copy.slot().storage().vkBuffer(), region);
                }
                VulkanCommandEncoder.memoryBarrier(commands, stack);
                // Terrain that left the card may be read by the CPU later, for storage.
                if (movedOffCard) vkCmdPipelineBarrier(commands, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0,
                        VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT), null, null);
                require(vkEndCommandBuffer(commands) == VK_SUCCESS, "Could not record the terrain upload");
                encoder.execute(commands);
            }
        }
    }

    private VulkanGpuBuffer written(String name, int usage, int bytes, Consumer<ByteBuffer> writer) {
        var result = buffer(name, usage | GpuBuffer.USAGE_MAP_WRITE, bytes);
        try (var mapping = result.map(false, true)) { writer.accept(mapping.data().order(ByteOrder.LITTLE_ENDIAN)); }
        return result;
    }

    private VulkanGpuBuffer buffer(String name, int usage, long bytes) {
        return (VulkanGpuBuffer) frontend.createBuffer(() -> "Unified " + name, usage, bytes);
    }

    /** Pipeline inputs of a terrain program compiled with section offsets. */
    static List<GraphicsPipelines.Attribute> attributes(PackPrepareProgram.Stage vertex) {
        var result = new ArrayList<GraphicsPipelines.Attribute>();
        for (var resource : vertex.usage().active()) {
            var item = resource.declaration();
            if (item.kind() != SpirvReflection.Kind.INPUT) continue;
            var instance = instanceAttribute(item.name(), item.location());
            result.add(instance != null ? instance : switch (item.name()) {
                case LegacyShaderTranslator.TERRAIN_POSITION -> attribute(item, VK_FORMAT_R32G32_UINT, ResidentTerrainLayout.POSITION);
                case "urTranslator_color" -> attribute(item, VK_FORMAT_R8G8B8A8_UNORM, ResidentTerrainLayout.COLOR);
                case LegacyShaderTranslator.TERRAIN_DATA -> attribute(item, VK_FORMAT_R32G32B32A32_UINT, ResidentTerrainLayout.DATA);
                case LegacyShaderTranslator.TERRAIN_BLOCK -> attribute(item, VK_FORMAT_R32_UINT, ResidentTerrainLayout.MID_BLOCK);
                default -> throw new IllegalStateException("Unknown terrain vertex input " + item.name());
            });
        }
        require(result.stream().filter(item -> item.binding() == INSTANCE_BINDING).count() >= 2,
                "The terrain program was compiled without section offsets");
        return List.copyOf(result);
    }

    private static GraphicsPipelines.Attribute attribute(SpirvReflection.Resource item, int format, int offset) {
        return new GraphicsPipelines.Attribute(item.location(), format, offset);
    }

    /** The per-section inputs, or null when {@code name} is an ordinary vertex input. */
    static GraphicsPipelines.Attribute instanceAttribute(String name, int location) {
        return switch (name) {
            case LegacyShaderTranslator.REGION_OFFSET -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32B32_SFLOAT,
                    ResidentTerrainLayout.REGION_OFFSET, INSTANCE_BINDING);
            case LegacyShaderTranslator.SECTION_OFFSET -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32B32_SFLOAT,
                    ResidentTerrainLayout.SECTION_OFFSET, INSTANCE_BINDING);
            case LegacyShaderTranslator.TEXTURE_SHRINK -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32_SFLOAT,
                    ResidentTerrainLayout.TEXTURE_SHRINK, INSTANCE_BINDING);
            case "mc_chunkFade" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32_SFLOAT, ResidentTerrainLayout.FADE, INSTANCE_BINDING);
            default -> null;
        };
    }

    Map<String, Object> statistics() {
        var result = new LinkedHashMap<String, Object>();
        result.put("sections", sections.size());
        result.put("sectionUploads", uploads);
        result.put("uploadedBytes", uploadedBytes);
        result.put("sectionRetirements", retirements);
        pages.statistics(result);
        result.put("bytesMovedOntoCard", movedOnto);
        result.put("bytesMovedOffCard", movedOff);
        if (Offload.ENABLED) result.put("gameTerrain", GameTerrainPages.statistics());
        if (cells != null) result.put("cells", cells.statistics());
        if (storage != null) result.put("storage", Map.of("bytes", storage.bytes(), "peakBytes", peakStored, "sectionsStored", storedSections,
                "sectionsLoaded", loadedSections, "sectionsLate", lateSections));
        result.put("frames", frames);
        result.put("framesWithWaitingSections", framesWaiting);
        result.put("maxWaitingSections", maxWaiting);
        result.put("waitingSections", waiting);
        result.put("duplicateDraws", duplicates);
        result.put("facesInView", facesListed);
        result.put("facesDrawn", facesDrawn);
        result.put("motion", motion.toString());
        return result;
    }

    /** Buffers are destroyed by the game after its last submission that uses them. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        sections.values().forEach(ResidentTerrain::forget);
        sections.clear();
        retiring.clear();
        reusable.clear();
        away.clear();
        copying.clear();
        if (storage != null) storage.close();
        if (cells != null) cells.close();
        pages.close();
        staging.close();
        quadIndices.close();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
