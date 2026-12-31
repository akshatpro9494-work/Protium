package dev.unifiedrenderer.integration.plain;

import dev.unifiedrenderer.game.Terrain;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.unifiedrenderer.integration.VideoRoom;
import dev.unifiedrenderer.integration.scene.FarPlacement;
import dev.unifiedrenderer.integration.scene.QuadGroups;
import dev.unifiedrenderer.resources.PagedGeometryArena;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.lwjgl.system.MemoryUtil;

import java.util.ArrayDeque;
import java.util.Queue;

/** Terrain beyond the game's sections for the look without a shader pack: the same small vertices, in buffers of its own. */
public final class PlainFar {
    /** What one frame brings into video memory. */
    public static final int FRAME_BYTES = 2 << 20;
    private static final int PAGE_QUADS = (32 << 20) / PlainVertex.QUAD_BYTES;
    /** Frames after which the graphics card has finished with what is gone. */
    private static final int IN_FLIGHT = 4;
    private static final PagedGeometryArena<GpuBuffer> pages = new PagedGeometryArena<>(PAGE_QUADS, Long.MAX_VALUE, quads -> {
        long bytes = quads * PlainVertex.QUAD_BYTES;
        return VideoRoom.forFarTerrain(bytes) ? RenderSystem.getDevice().createBuffer(() -> "Unified distant terrain", Terrain.VERTICES | GpuBuffer.USAGE_COPY_DST, bytes) : null;
    }, GpuBuffer::close);

    private record Gone(PagedGeometryArena.Slot<GpuBuffer> slot, long frame) {}

    private static final Queue<Gone> gone = new ArrayDeque<>();
    private static final ThreadLocal<Moved> MOVED = ThreadLocal.withInitial(Moved::new);
    private static long frame;

    /** The quads of one part in the game's format. */
    private static final class Moved {
        private long address;
        private int capacity;

        void reserve(int bytes) {
            if (bytes <= capacity) return;
            capacity = bytes + bytes / 2;
            address = MemoryUtil.nmemReallocChecked(address, capacity);
        }
    }

    private PlainFar() {}

    /** The mesh of one section. Of the render thread once it is built. */
    public static final class Tile {
        private final PlainMesh mesh;
        private final int x, y, z;
        /** The vertices of all layers until they are in video memory. */
        private long data;
        private final int[] offsets;
        private final int bytes;
        private PagedGeometryArena.Slot<GpuBuffer> slot;
        private boolean closed;

        private Tile(PlainMesh mesh, FarPlacement at, long data, int[] offsets, int bytes) {
            this.mesh = mesh;
            x = (at.sectionX() << 4) + at.shift();
            y = at.sectionY() << 4;
            z = (at.sectionZ() << 4) + at.shift();
            this.data = data;
            this.offsets = offsets;
            this.bytes = bytes;
        }

        int place() { return mesh.place; }
        public boolean stored() { return slot != null; }

        /** @return the bytes that were moved, or -1 without room */
        public int store() {
            RenderSystem.assertOnRenderThread();
            slot = pages.allocate(Math.ceilDiv(bytes, PlainVertex.QUAD_BYTES)).orElse(null);
            if (slot == null) return -1;
            long first = slot.first() * PlainVertex.QUAD_BYTES;
            RenderSystem.getDevice().createCommandEncoder().writeToBuffer(slot.storage().slice(first, bytes), MemoryUtil.memByteBuffer(data, bytes));
            MemoryUtil.nmemFree(data);
            data = 0;
            for (int layer = 0; layer < offsets.length; layer++)
                if (mesh.layers[layer] != null) PlainTerrain.placed(mesh, layer, x, y, z, slot.storage(), first + offsets[layer]);
            return bytes;
        }

        public void close() {
            if (closed) return;
            closed = true;
            MemoryUtil.nmemFree(data);
            data = 0;
            if (slot == null) return;
            PlainTerrain.gone(mesh);
            synchronized (gone) { gone.add(new Gone(slot, frame)); }
        }
    }

    /** On the thread that built {@code results}. Null when the part has nothing to draw. */
    public static Tile build(SectionCompiler.Results results, FarPlacement at) {
        var layers = new PlainMesh.Layer[PlainMesh.LAYERS.length];
        var offsets = new int[layers.length];
        var scratch = PlainMesh.scratch();
        scratch.reset();
        int bytes = 0;
        for (var entry : results.renderedLayers.entrySet()) {
            var layer = entry.getKey();
            var data = entry.getValue();
            long from = MemoryUtil.memAddress(Terrain.vertices(data, layer));
            int quads = data.drawState().vertexCount() / 4;
            if (at.scale() != 1) {
                var moved = MOVED.get();
                quads = move(from, quads, at, moved);
                from = moved.address;
            }
            if (quads == 0) continue;
            var groups = layer.translucent() ? null : new QuadGroups();
            int packed = PlainVertex.pack(from, quads, groups, scratch);
            if (packed < 0) continue;
            int index = layer.ordinal();
            layers[index] = new PlainMesh.Layer(quads, packed, groups, null);
            offsets[index] = bytes;
            bytes += size(layers[index]);
            // The boxes behind the quads may end in the middle of a vertex.
            bytes = (bytes + PlainVertex.BYTES - 1) / PlainVertex.BYTES * PlainVertex.BYTES;
        }
        if (bytes == 0) return null;
        long all = MemoryUtil.nmemAllocChecked(bytes);
        for (int i = 0; i < layers.length; i++) if (layers[i] != null) {
            int size = size(layers[i]);
            MemoryUtil.memCopy(MemoryUtil.memAddress(scratch.view(layers[i].packed(), size)), all + offsets[i], size);
        }
        return new Tile(PlainMesh.of(layers), at, all, offsets, bytes);
    }

    private static int size(PlainMesh.Layer layer) {
        return layer.quads() * PlainVertex.QUAD_BYTES + (layer.groups() == null || !PlainTerrain.CLUSTERS ? 0 : PlainVertex.boxes(layer.quads()));
    }

    /** Copies the quads of the part to their real places. */
    private static int move(long from, int quads, FarPlacement at, Moved into) {
        into.reserve(quads * 4 * PlainVertex.GAME_BYTES);
        int count = 0;
        for (int quad = 0; quad < quads; quad++) {
            long corners = from + (long) quad * 4 * PlainVertex.GAME_BYTES;
            float x = 0, z = 0;
            for (int i = 0; i < 4; i++) {
                x += MemoryUtil.memGetFloat(corners + i * PlainVertex.GAME_BYTES);
                z += MemoryUtil.memGetFloat(corners + i * PlainVertex.GAME_BYTES + 8);
            }
            if (!at.holds(x / 4, z / 4)) continue;
            long to = into.address + (long) count++ * 4 * PlainVertex.GAME_BYTES;
            MemoryUtil.memCopy(corners, to, 4 * PlainVertex.GAME_BYTES);
            for (int i = 0; i < 4; i++) {
                long corner = to + i * PlainVertex.GAME_BYTES;
                MemoryUtil.memPutFloat(corner, at.x(MemoryUtil.memGetFloat(corner)));
                MemoryUtil.memPutFloat(corner + 8, at.z(MemoryUtil.memGetFloat(corner + 8)));
            }
        }
        return count;
    }

    static void endFrame() {
        frame++;
        synchronized (gone) { while (!gone.isEmpty() && frame - gone.peek().frame > IN_FLIGHT) pages.free(gone.remove().slot); }
    }

    public static long bytes() { return pages.usage().capacity() * PlainVertex.QUAD_BYTES; }

    static void close() {
        gone.clear();
        pages.close();
    }
}
