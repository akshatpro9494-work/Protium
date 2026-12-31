package dev.unifiedrenderer.integration.plain;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.pipeline.IndexType;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.integration.scene.QuadGroups;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * What the draws of each built section are made from, in one table outside of the Java heap: a frame looks at every visible
 * section, and collecting this from the objects that hold it took a third of the render thread's time at 8 chunks.
 *
 * <p>Only the render thread touches the table. Other threads hand in meshes that are gone, and their places are free again
 * after the frame.
 */
final class PlainSections {
    /** One record: the origin of the section and three layers. Offsets are in bytes. */
    static final int X = 0, Y = 4, Z = 8, LAYER = 64, LAYER_BYTES = 128, BYTES = LAYER + 3 * LAYER_BYTES;
    /** Of a layer: the {@link Page} (negative while the layer is not in GPU memory), where it lies there, and its {@link QuadGroups}. */
    static final int PAGE = 0, FIRST_VERTEX = 4, FIRST_INDEX = 8, QUADS = 12, GROUPS = 16;

    /** Draws that share their buffers. A page belongs to one layer, because the game keeps a buffer for each. */
    static final class Page {
        GpuBuffer vertices, indices;
        IndexType type;
        private int users;
        /** The draws of this frame: five integers each, or four for a draw in clusters. */
        int[] commands = new int[5 * 1024];
        int count, largest;

        void add(int firstIndex, int firstVertex, int quads, int row) {
            if (count + 5 > commands.length) commands = java.util.Arrays.copyOf(commands, 2 * commands.length);
            commands[count] = quads * 6;
            commands[count + 1] = 1;
            commands[count + 2] = firstIndex;
            commands[count + 3] = firstVertex;
            commands[count + 4] = row;
            count += 5;
            if (quads > largest) largest = quads;
        }

        /**
         * Draws clusters, as many as a task shader looks at with each command.
         *
         * @param vertex where the layer starts, with the boxes behind its quads
         * @param quads  of the layer
         */
        void addClusters(int vertex, int quads, int first, int end, int row) {
            for (int from = first; from < end; from += TerrainMeshShader.TASK_CLUSTERS) {
                if (count + 4 > commands.length) commands = java.util.Arrays.copyOf(commands, 2 * commands.length);
                int quad = from * PlainMeshShader.CLUSTER_QUADS;
                // A layer may start at any vertex, so the shader counts in vertices here.
                commands[count] = vertex + quad * 4;
                commands[count + 1] = Math.min(quads, Math.min(end, from + TerrainMeshShader.TASK_CLUSTERS) * PlainMeshShader.CLUSTER_QUADS) - quad;
                commands[count + 2] = row;
                commands[count + 3] = vertex * (PlainVertex.BYTES / TerrainMeshShader.BOX_BYTES) + quads * (PlainVertex.QUAD_BYTES / TerrainMeshShader.BOX_BYTES) + from;
                count += 4;
            }
        }
    }

    final List<Page> pages = new ArrayList<>();
    private final IntArrayList free = new IntArrayList();
    private final ConcurrentLinkedQueue<PlainMesh> gone = new ConcurrentLinkedQueue<>();
    private long table;
    private int capacity, used;

    long at(int place) { return table + (long) place * BYTES; }

    /** The game put vertices or sorted indices of a layer into GPU memory. */
    void place(PlainMesh mesh, int layer, int x, int y, int z, GpuBuffer vertices, long vertexOffset, GpuBuffer indices, long indexOffset) {
        if (mesh.gone) return;
        if (mesh.place < 0) {
            mesh.place = take();
            long at = at(mesh.place);
            MemoryUtil.memSet(at, 0, BYTES);
            MemoryUtil.memPutInt(at + X, x);
            MemoryUtil.memPutInt(at + Y, y);
            MemoryUtil.memPutInt(at + Z, z);
            for (int i = 0; i < mesh.layers.length; i++) MemoryUtil.memPutInt(at + LAYER + i * LAYER_BYTES + PAGE, -1);
        }
        var from = mesh.layers[layer];
        long at = at(mesh.place) + LAYER + layer * LAYER_BYTES;
        leave(MemoryUtil.memGetInt(at + PAGE));
        MemoryUtil.memPutInt(at + PAGE, enter(vertices, indices, indices == null ? null : from.indexType()));
        MemoryUtil.memPutInt(at + FIRST_VERTEX, (int) (vertexOffset / PlainVertex.BYTES));
        MemoryUtil.memPutInt(at + FIRST_INDEX, indices == null ? 0 : (int) (indexOffset / from.indexType().bytes));
        MemoryUtil.memPutInt(at + QUADS, from.quads());
        if (from.groups() != null) from.groups().write(at + GROUPS);
    }

    /** On any thread. */
    void remove(PlainMesh mesh) {
        mesh.gone = true;
        gone.add(mesh);
    }

    /** After the draws of a frame are recorded. */
    void endFrame() {
        for (PlainMesh mesh; (mesh = gone.poll()) != null; ) {
            if (mesh.place < 0) continue;
            for (int layer = 0; layer < mesh.layers.length; layer++) leave(MemoryUtil.memGetInt(at(mesh.place) + LAYER + layer * LAYER_BYTES + PAGE));
            free.push(mesh.place);
            mesh.place = -1;
        }
    }

    private int take() {
        if (!free.isEmpty()) return free.popInt();
        if (used == capacity) {
            capacity = Math.max(4096, 2 * capacity);
            table = MemoryUtil.nmemReallocChecked(table, (long) capacity * BYTES);
        }
        return used++;
    }

    private int enter(GpuBuffer vertices, GpuBuffer indices, IndexType type) {
        int empty = -1;
        for (int i = 0; i < pages.size(); i++) {
            var page = pages.get(i);
            if (page.users == 0) empty = i;
            else if (page.vertices == vertices && page.indices == indices && page.type == type) {
                page.users++;
                return i;
            }
        }
        if (empty < 0) {
            empty = pages.size();
            pages.add(new Page());
        }
        var page = pages.get(empty);
        page.vertices = vertices;
        page.indices = indices;
        page.type = type;
        page.users = 1;
        return empty;
    }

    private void leave(int index) {
        if (index < 0) return;
        var page = pages.get(index);
        if (--page.users == 0) page.vertices = page.indices = null;
    }

    void close() {
        endFrame();
        MemoryUtil.nmemFree(table);
        table = 0;
        capacity = used = 0;
        free.clear();
        pages.clear();
    }
}
