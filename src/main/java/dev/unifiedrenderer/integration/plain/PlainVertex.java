package dev.unifiedrenderer.integration.plain;

import dev.unifiedrenderer.game.Terrain;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.integration.scene.QuadGroups;
import dev.unifiedrenderer.integration.scene.TerrainClusters;
import org.lwjgl.system.MemoryUtil;


/**
 * Terrain vertices of 16 bytes in place of the game's 28: the position in steps of 1/2048 block, both light levels as bytes and
 * texture coordinates in steps of 1/65536 of the atlas. All of these hold what block models use exactly. The game's own vertex
 * shader reads them through {@link Terrain#small}, so the picture stays the game's, also with a resource pack that changes the shader.
 */
final class PlainVertex {
    static final int BYTES = 16, GAME_BYTES = 28, QUAD_BYTES = 4 * BYTES;
    private static final int COLOR = 8, TEXTURE = 12;
    private static final int GAME_COLOR = 12, GAME_TEXTURE = 16, GAME_LIGHT = 24;
    /** Blocks may reach out of their section by half of one. */
    private static final float ORIGIN = 8, STEPS = 2048;

    static final VertexFormat FORMAT = VertexFormat.builder(0)
            .addAttribute("PlainPosition", GpuFormat.RGBA16_UINT)
            .addAttribute("Color", GpuFormat.RGBA8_UNORM)
            .addAttribute("PlainTexture", GpuFormat.RG16_UINT)
            .build();

    static {
        if (Terrain.VERTEX_BYTES != GAME_BYTES || FORMAT.getVertexSize() != BYTES)
            throw new IllegalStateException("The terrain vertices of the game are not the known ones");
    }

    private PlainVertex() {}

    /** Memory of one thread that builds sections. */
    static final class Scratch {
        private long address;
        private int capacity, used;
        private byte[] groups = new byte[0];
        private final int[] next = new int[QuadGroups.COUNT];
        /** Null when no clusters are drawn. */
        final TerrainClusters clusters = PlainTerrain.CLUSTERS ? new TerrainClusters(PlainMeshShader.CLUSTER_QUADS) : null;
        private final float[] x = new float[4], y = new float[4], z = new float[4];

        void reset() { used = 0; }

        /** Earlier layers of the same section move along when the memory grows, so callers keep offsets. */
        private int reserve(int bytes) {
            if (capacity - used < bytes) {
                capacity = Math.max(2 * capacity, used + bytes + (64 << 10));
                address = MemoryUtil.nmemReallocChecked(address, capacity);
            }
            int at = used;
            used += bytes;
            return at;
        }

        java.nio.ByteBuffer view(int offset, int bytes) { return MemoryUtil.memByteBuffer(address + offset, bytes); }
    }

    /**
     * Packs the quads at {@code from} behind what {@code scratch} holds.
     *
     * @param groups receives the quads by direction, or null when they have to keep their order
     * @return the offset of the packed quads, or -1 when a block reaches too far out of its section
     */
    static int pack(long from, int quads, QuadGroups groups, Scratch scratch) {
        boolean clusters = groups != null && scratch.clusters != null;
        int offset = scratch.reserve(quads * QUAD_BYTES + (clusters ? boxes(quads) : 0));
        long to = scratch.address + offset;
        if (groups == null) {
            for (int i = 0; i < 4 * quads; i++) if (!vertex(from + (long) i * GAME_BYTES, to + (long) i * BYTES)) return -1;
            return offset;
        }
        if (clusters) scratch.clusters.clear();
        if (scratch.groups.length < quads) scratch.groups = new byte[quads + quads / 2];
        var of = scratch.groups;
        for (int quad = 0; quad < quads; quad++) of[quad] = (byte) group(from + (long) quad * 4 * GAME_BYTES, groups, scratch);
        groups.seal();
        if (clusters) {
            int[] places = scratch.clusters.places();
            for (int quad = 0; quad < quads; quad++) if (!quad(from + (long) quad * 4 * GAME_BYTES, to + (long) places[quad] * QUAD_BYTES)) return -1;
            MemoryUtil.memByteBuffer(to + (long) quads * QUAD_BYTES, boxes(quads)).put(scratch.clusters.boxes());
            return offset;
        }
        var next = scratch.next;
        for (int group = 0; group < QuadGroups.COUNT; group++) next[group] = groups.first(group);
        for (int quad = 0; quad < quads; quad++) {
            if (!quad(from + (long) quad * 4 * GAME_BYTES, to + (long) next[of[quad]]++ * QUAD_BYTES)) return -1;
        }
        return offset;
    }

    /** Bytes of the boxes behind the quads of a layer that is drawn in clusters. */
    static int boxes(int quads) { return (quads + PlainMeshShader.CLUSTER_QUADS - 1) / PlainMeshShader.CLUSTER_QUADS * TerrainMeshShader.BOX_BYTES; }

    private static boolean quad(long from, long to) {
        for (int i = 0; i < 4; i++) if (!vertex(from + i * GAME_BYTES, to + i * BYTES)) return false;
        return true;
    }

    /** Which way the front of a quad points follows from its corners alone, as it does for the GPU. */
    private static int group(long quad, QuadGroups groups, Scratch scratch) {
        float[] x = scratch.x, y = scratch.y, z = scratch.z;
        for (int i = 0; i < 4; i++) {
            long corner = quad + i * GAME_BYTES;
            x[i] = MemoryUtil.memGetFloat(corner);
            y[i] = MemoryUtil.memGetFloat(corner + 4);
            z[i] = MemoryUtil.memGetFloat(corner + 8);
        }
        float ax = x[2] - x[0], ay = y[2] - y[0], az = z[2] - z[0], bx = x[3] - x[1], by = y[3] - y[1], bz = z[3] - z[1];
        float nx = ay * bz - az * by, ny = az * bx - ax * bz, nz = ax * by - ay * bx;
        float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
        int group = length == 0 ? QuadGroups.REST : QuadGroups.group(x, y, z, nx / length, ny / length, nz / length, true);
        groups.count(group, x, y, z);
        if (scratch.clusters != null) scratch.clusters.add(group, x, y, z);
        return group;
    }

    private static boolean vertex(long from, long to) {
        int x = steps(MemoryUtil.memGetFloat(from)), y = steps(MemoryUtil.memGetFloat(from + 4)), z = steps(MemoryUtil.memGetFloat(from + 8));
        if (((x | y | z) & ~0xffff) != 0) return false;
        int light = MemoryUtil.memGetInt(from + GAME_LIGHT);
        MemoryUtil.memPutInt(to, x | y << 16);
        MemoryUtil.memPutInt(to + 4, z | (light & 0xff) << 16 | (light >>> 16 & 0xff) << 24);
        MemoryUtil.memPutInt(to + COLOR, MemoryUtil.memGetInt(from + GAME_COLOR));
        MemoryUtil.memPutInt(to + TEXTURE, texture(MemoryUtil.memGetFloat(from + GAME_TEXTURE)) | texture(MemoryUtil.memGetFloat(from + GAME_TEXTURE + 4)) << 16);
        return true;
    }

    private static int steps(float position) { return Math.round((position + ORIGIN) * STEPS); }
    private static int texture(float coordinate) { return Math.clamp(Math.round(coordinate * 65536), 0, 65535); }
}
