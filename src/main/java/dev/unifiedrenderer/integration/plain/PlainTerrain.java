package dev.unifiedrenderer.integration.plain;

import dev.unifiedrenderer.game.Textures;
import dev.unifiedrenderer.game.Terrain;
import dev.unifiedrenderer.game.WorldState;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.far.FarTerrain;
import dev.unifiedrenderer.integration.scene.QuadGroups;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.MappableRingBuffer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;

/**
 * Terrain while no shader pack is selected. The game keeps building sections, storing them in GPU memory and drawing the frame;
 * this makes the vertices small, leaves out faces that point away from the camera and issues the draws. Everything else in the
 * frame is the game's own, so its look is too.
 */
public final class PlainTerrain {
    /** Whether this process may ever draw this way; without it nothing about the game changes. */
    public static final boolean POSSIBLE = RenderMode.CURRENT == RenderMode.PLAY && dev.unifiedrenderer.settings.Setting.PLAIN_TERRAIN.on();
    /** Whether terrain may be drawn in clusters that leave out what is hidden, see {@link PlainMeshes}. Asked of the game's device before it exists. */
    public static final boolean CLUSTERS = POSSIBLE && dev.unifiedrenderer.settings.Setting.PLAIN_MESH_SHADERS.on();
    /** From this many faces in a frame on, leaving out the hidden ones saves more time than finding them takes. */
    private static final long CLUSTER_FACES = Long.getLong("unifiedrenderer.plainClusterFaces", 900_000);
    /** Vertices of both sizes start at multiples of this, so sections of either kind can share the game's buffers. */
    public static final int ALIGNMENT = 112;
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    private static final int ROW_BYTES = 16;

    /** Set by the render thread together with a rebuild of all sections; read by the threads that build them. */
    private static volatile boolean active;
    /** Why this cannot draw, until the resources change. */
    private static volatile String refusal;

    /** The game's section. */
    public interface Section {
        /** Where it is in {@link PlainSections}, negative while there is nothing to draw. */
        int unifiedRenderer$place();
        boolean unifiedRenderer$blockEntities();
    }

    /** Neighboring translucent draws that share their buffers. */
    private record Stretch(PlainSections.Page page, int first, int count) {}

    private static final int TRANSLUCENT = ChunkSectionLayer.TRANSLUCENT.ordinal();
    private static final PlainSections sections = new PlainSections();
    /** The pages that solid and cutout draws of this frame use, in the order of their first draw. */
    private static final List<List<PlainSections.Page>> drawn = List.of(new ArrayList<>(), new ArrayList<>());
    /** The translucent layers of this frame, and all their commands. */
    private static long[] sorted = new long[256];
    private static int[] sortedRows = new int[256];
    private static final PlainSections.Page sortedDraws = new PlainSections.Page();
    private static final List<Stretch> stretches = new ArrayList<>();
    private static long rows, frames, sectionsDrawn, facesDrawn, draws;
    private static long lastFaces;
    private static int rowCapacity, commandsUsed;
    private static MappableRingBuffer commandBuffers;
    private static volatile PlainMeshShader.Sources shaders;
    private static PlainMeshes meshes;
    /** Terrain that {@link #recordOpaque} still has to draw. */
    private static PlainMeshes.Frame waiting;

    private PlainTerrain() {}

    public static boolean active() { return active; }

    /** Changes who draws terrain. The caller rebuilds all sections before the next frame. */
    public static void use(boolean plain) {
        RenderSystem.assertOnRenderThread();
        active = POSSIBLE && plain && refusal == null;
        if (POSSIBLE) LOGGER.info("Terrain without a shader pack: {}", active ? "drawn by this mod" : refusal != null ? "drawn by the game, " + refusal : "not in use");
    }

    /** New resources may contain what the old ones lacked. */
    public static void resourcesChanged() { refusal = null; }

    /** The game compiles its shaders again, on any thread. */
    static void shaders(PlainMeshShader.Sources current) { shaders = current; }

    private static boolean clusters(boolean usual) {
        if (!CLUSTERS || !usual) return false;
        var current = shaders;
        if (current != null) {
            shaders = null;
            if (meshes != null) meshes.close();
            meshes = new PlainMeshes(current);
        }
        return meshes != null && lastFaces >= CLUSTER_FACES && meshes.ready(Minecraft.getInstance().gameRenderer.mainRenderTarget());
    }

    /** Whether {@link #recordOpaque} has something to draw. */
    public static boolean waiting() { return waiting != null; }

    /** Right before the game's main pass, which then finds nothing solid left to draw. */
    public static void recordOpaque(GpuSampler sampler, GpuTextureView lightmap) {
        if (waiting == null) return;
        meshes.record(waiting, Minecraft.getInstance().gameRenderer.mainRenderTarget(), sampler, lightmap);
        waiting = null;
    }

    /** Once per frame, outside the world: the game takes over when this cannot draw. */
    public static void tick() {
        if (!active || refusal == null) return;
        use(false);
        if (Minecraft.getInstance().level != null) Minecraft.getInstance().levelExtractor.allChanged();
    }

    /** On the thread that built the section. Null when the game's own vertices stay. */
    public static PlainMesh pack(SectionCompiler.Results results) {
        if (!active || results.renderedLayers.isEmpty()) return null;
        var mesh = PlainMesh.pack(results);
        if (mesh == null) refusal = "because a block reaches more than half a section out of its own";
        return mesh;
    }

    /** The game put vertices or sorted indices of a layer into GPU memory. */
    public static void placed(RenderSection section, PlainMesh mesh, ChunkSectionLayer layer, SectionRenderDispatcher.RenderSectionBufferSlice slice) {
        RenderSystem.assertOnRenderThread();
        if (slice == null) return;
        var origin = section.getRenderOrigin();
        sections.place(mesh, layer.ordinal(), origin.getX(), origin.getY(), origin.getZ(), slice.vertexBuffer(), slice.vertexBufferOffset(),
                slice.indexBuffer(), slice.indexBuffer() == null ? 0 : slice.indexBufferOffset());
    }

    /** The same for a mesh that has buffers of its own. */
    static void placed(PlainMesh mesh, int layer, int x, int y, int z, GpuBuffer vertices, long offset) { sections.place(mesh, layer, x, y, z, vertices, offset, null, 0); }

    /** On any thread: the game dropped the mesh. */
    public static void gone(PlainMesh mesh) { sections.remove(mesh); }

    /** The terrain draws of this frame. @param order whether translucent sections have to be drawn from far to near @param usual whether solid terrain gets the pipelines of {@link Terrain#opaque} */
    public static ChunkSectionsToRender prepare(List<RenderSection> visible, Matrix4fc view, boolean order, long fadeMillis, Vec3 camera, boolean usual) {
        boolean clusters = clusters(usual);
        long facesBefore = facesDrawn;
        waiting = null;
        for (var pages : drawn) pages.clear();
        int row = 0, sortedCount = 0;
        if (FarTerrain.frame(Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState, false)) visible = FarTerrain.near(visible);
        var beyond = FarTerrain.plain();
        reserveRows(visible.size() + beyond.size());
        long now = Util.getMillis();
        // Relative to a whole block, so that single numbers are exact enough far away from the origin.
        int blockX = Mth.floor(camera.x), blockY = Mth.floor(camera.y), blockZ = Mth.floor(camera.z);
        float eyeX = (float) (camera.x - blockX), eyeY = (float) (camera.y - blockY), eyeZ = (float) (camera.z - blockZ);
        for (int i = 0, near = visible.size(), count = near + beyond.size(); i < count; i++) {
            var section = i < near ? visible.get(i) : null;
            int place = section != null ? ((Section) section).unifiedRenderer$place() : beyond.get(i - near).place();
            if (place < 0) continue;
            long from = sections.at(place);
            int x = MemoryUtil.memGetInt(from + PlainSections.X), y = MemoryUtil.memGetInt(from + PlainSections.Y), z = MemoryUtil.memGetInt(from + PlainSections.Z);
            float cameraX = blockX - x + eyeX, cameraY = blockY - y + eyeY, cameraZ = blockZ - z + eyeZ;
            boolean shown = false;
            for (int layer = 0; layer < TRANSLUCENT; layer++) shown |= faces(from + PlainSections.LAYER + layer * PlainSections.LAYER_BYTES, layer, row, cameraX, cameraY, cameraZ, clusters);
            long translucent = from + PlainSections.LAYER + TRANSLUCENT * PlainSections.LAYER_BYTES;
            if (MemoryUtil.memGetInt(translucent + PlainSections.PAGE) >= 0) {
                if (sortedCount == sorted.length) {
                    sorted = Arrays.copyOf(sorted, 2 * sortedCount);
                    sortedRows = Arrays.copyOf(sortedRows, 2 * sortedCount);
                }
                sorted[sortedCount] = translucent;
                sortedRows[sortedCount++] = row;
                shown = true;
            }
            if (!shown) continue;
            long at = rows + (long) row++ * ROW_BYTES;
            MemoryUtil.memPutInt(at, x);
            MemoryUtil.memPutInt(at + 4, y);
            MemoryUtil.memPutInt(at + 8, z);
            MemoryUtil.memPutFloat(at + 12, section == null ? 1 : WorldState.visibility(section, now, fadeMillis));
        }
        stretches.clear();
        int start = 0, last = -1;
        for (int i = 0; i < sortedCount; i++) {
            int at = order ? sortedCount - 1 - i : i, page = MemoryUtil.memGetInt(sorted[at] + PlainSections.PAGE);
            if (page != last && last >= 0) {
                stretches.add(new Stretch(sections.pages.get(last), start, sortedDraws.count - start));
                start = sortedDraws.count;
            }
            last = page;
            sortedDraws.add(MemoryUtil.memGetInt(sorted[at] + PlainSections.FIRST_INDEX), MemoryUtil.memGetInt(sorted[at] + PlainSections.FIRST_VERTEX),
                    MemoryUtil.memGetInt(sorted[at] + PlainSections.QUADS), sortedRows[at]);
        }
        if (last >= 0) stretches.add(new Stretch(sections.pages.get(last), start, sortedDraws.count - start));
        var result = toRender(view, row, clusters);
        lastFaces = facesDrawn - facesBefore;
        return result;
    }

    /** One draw for each stretch of faces the camera may see. */
    private static boolean faces(long from, int layer, int row, float x, float y, float z, boolean clusters) {
        int index = MemoryUtil.memGetInt(from + PlainSections.PAGE);
        if (index < 0) return false;
        long groups = from + PlainSections.GROUPS;
        int visible = QuadGroups.visibleFlat(groups, x, y, z), start = 0, first = 0, end = 0;
        var page = sections.pages.get(index);
        int before = page.count, drawnClusters = 0, quads = MemoryUtil.memGetInt(from + PlainSections.QUADS), vertex = MemoryUtil.memGetInt(from + PlainSections.FIRST_VERTEX);
        for (int group = 0; group < QuadGroups.COUNT; group++) {
            int stop = QuadGroups.end(groups, group);
            if (start != stop && (visible & 1 << group) != 0) {
                if (start != end) {
                    if (end != first) {
                        if (clusters) drawnClusters = clusters(page, vertex, quads, first, end, drawnClusters, row);
                        else page.add(0, vertex + first * 4, end - first, row);
                    }
                    first = start;
                }
                end = stop;
            }
            start = stop;
        }
        if (end != first) {
            if (clusters) clusters(page, vertex, quads, first, end, drawnClusters, row);
            else page.add(0, vertex + first * 4, end - first, row);
        }
        if (page.count == before) return false;
        if (before == 0) drawn.get(layer).add(page);
        return true;
    }

    /** Faces that share a cluster with others are drawn with them, but no cluster twice. @return the clusters up to which all is drawn */
    private static int clusters(PlainSections.Page page, int vertex, int quads, int first, int end, int drawn, int row) {
        int from = Math.max(drawn, first / PlainMeshShader.CLUSTER_QUADS), to = (end + PlainMeshShader.CLUSTER_QUADS - 1) / PlainMeshShader.CLUSTER_QUADS;
        page.addClusters(vertex, quads, from, to, row);
        return to;
    }

    /** Draw commands of this frame. More than one view may be drawn between two submissions, so each gets its own part. */
    private static GpuBufferSlice commandRoom(int bytes) {
        if (commandBuffers == null || commandBuffers.size() - commandsUsed < bytes) {
            // The game destroys the old buffers once no frame in flight reads them.
            if (commandBuffers != null) commandBuffers.close();
            commandBuffers = new MappableRingBuffer(() -> "Unified plain terrain commands", GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_INDIRECT_PARAMETERS,
                    Math.max(256 << 10, 2 * (commandsUsed + bytes)));
            commandsUsed = 0;
        }
        var room = commandBuffers.currentBuffer().slice(commandsUsed, bytes);
        commandsUsed += bytes;
        return room;
    }

    /** Before the game submits its frame. */
    public static void endFrame() {
        sections.endFrame();
        PlainFar.endFrame();
        if (commandsUsed == 0) return;
        commandBuffers.rotate();
        commandsUsed = 0;
    }

    /** Per frame, for the test reports. */
    public static java.util.Map<String, Object> statistics() {
        double each = Math.max(1, frames);
        return java.util.Map.of("frames", frames, "sections", sectionsDrawn / each, "facesDrawn", facesDrawn / each, "draws", draws / each);
    }

    public static void close() {
        if (frames != 0) LOGGER.info("Plain terrain, per frame: {}", statistics());
        if (commandBuffers != null) commandBuffers.close();
        commandBuffers = null;
        commandsUsed = 0;
        FarTerrain.end();
        sections.close();
        PlainFar.close();
        if (meshes != null) meshes.close();
        meshes = null;
        waiting = null;
    }

    private static void reserveRows(int count) {
        if (count <= rowCapacity) return;
        rowCapacity = count + count / 2;
        rows = MemoryUtil.nmemReallocChecked(rows, (long) rowCapacity * ROW_BYTES);
    }

    private static ChunkSectionsToRender toRender(Matrix4fc view, int rowCount, boolean clusters) {
        frames++;
        sectionsDrawn += rowCount;
        var layers = new EnumMap<ChunkSectionLayer, List<Terrain.Draws>>(ChunkSectionLayer.class);
        int integers = sortedDraws.count, largest = sortedDraws.largest, clusterIntegers = 0;
        for (var pages : drawn) for (var page : pages) {
            if (clusters) clusterIntegers += page.count;
            else integers += page.count;
            largest = Math.max(largest, page.largest);
        }
        draws += integers / 5 + clusterIntegers / 4;
        GpuBufferSlice sectionRows = null, clusterCommands = null;
        var clusterDraws = List.<List<PlainMeshes.Draw>>of(new ArrayList<>(), new ArrayList<>());
        for (var layer : PlainMesh.LAYERS) layers.put(layer, integers == 0 ? List.of() : new ArrayList<>());
        var memory = RenderSystem.getDevice().createCommandEncoder().transientMemory();
        if (rowCount != 0) sectionRows = memory.uploadGpu(MemoryUtil.memByteBuffer(rows, rowCount * ROW_BYTES), 256, GpuBuffer.USAGE_VERTEX);
        if (clusterIntegers != 0) {
            var commands = MemoryUtil.memAllocInt(clusterIntegers);
            for (int layer = 0; layer < TRANSLUCENT; layer++) for (var page : drawn.get(layer)) {
                clusterDraws.get(layer).add(new PlainMeshes.Draw((VulkanGpuBuffer) page.vertices, commands.position() / 4, page.count / 4));
                commands.put(page.commands, 0, page.count);
                for (int i = 1; i < page.count; i += 4) facesDrawn += page.commands[i];
                page.count = page.largest = 0;
            }
            clusterCommands = memory.uploadGpu(MemoryUtil.memByteBuffer(commands.flip()), 256, GpuBuffer.USAGE_VERTEX);
            MemoryUtil.memFree(commands);
        }
        if (integers != 0) {
            var room = commandRoom(integers * 4);
            try (var mapped = room.map(false, true)) {
                var into = mapped.data().order(ByteOrder.nativeOrder()).asIntBuffer();
                if (!clusters) for (int layer = 0; layer < TRANSLUCENT; layer++) for (var page : drawn.get(layer)) {
                    layers.get(PlainMesh.LAYERS[layer]).add(multiDraw(page, room, into.position(), page.count));
                    put(into, page);
                }
                for (var stretch : stretches) layers.get(ChunkSectionLayer.TRANSLUCENT).add(multiDraw(stretch.page, room, into.position() + stretch.first, stretch.count));
                put(into, sortedDraws);
            }
        }
        int indices = largest * 6;
        var atlas = Textures.view(TextureAtlas.LOCATION_BLOCKS);
        var transform = Terrain.transform(view, atlas);
        if (clusterCommands != null) waiting = new PlainMeshes.Frame(clusterDraws, sectionRows, clusterCommands, transform, atlas);
        var result = Terrain.frame(transform, layers, indices, sectionRows, atlas);
        ((Drawn) (Object) result).unifiedRenderer$small();
        return result;
    }

    private static Terrain.Draws multiDraw(PlainSections.Page page, GpuBufferSlice commands, int first, int count) {
        return new Terrain.Draws(page.vertices.slice(), page.indices == null ? null : page.indices.slice(),
                page.type, commands.slice(first * 4L, count * 4L), count / 5);
    }

    /** Moves the commands of {@code page} into {@code target} and makes room for those of the next frame. */
    private static void put(IntBuffer target, PlainSections.Page page) {
        target.put(page.commands, 0, page.count);
        for (int i = 0; i < page.count; i += 5) facesDrawn += page.commands[i] / 6;
        page.count = page.largest = 0;
    }

    /** Draws that need the pipelines for small vertices. */
    public interface Drawn { void unifiedRenderer$small(); }
}
