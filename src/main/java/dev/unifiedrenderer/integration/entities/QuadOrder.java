package dev.unifiedrenderer.integration.entities;

import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.pipeline.IndexType;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** The game's order of see-through quads, the farthest first, without a call for each comparison and each index. */
public final class QuadOrder {
    private QuadOrder() {}

    /** @return whether the indices were written; the game knows other orders too */
    public static boolean write(CompactVectorArray middles, IndexType type, ByteBuffer to, VertexSorting sorting) {
        var order = order(middles, sorting);
        if (order == null) return false;
        long at = MemoryUtil.memAddress(to);
        if (type == IndexType.SHORT) for (long quad : order) {
            int corner = (int) quad * 4;
            // As QuadIndices has them.
            MemoryUtil.memPutShort(at, (short) (corner + 2));
            MemoryUtil.memPutShort(at + 2, (short) corner);
            MemoryUtil.memPutShort(at + 4, (short) (corner + 1));
            MemoryUtil.memPutShort(at + 6, (short) corner);
            MemoryUtil.memPutShort(at + 8, (short) (corner + 2));
            MemoryUtil.memPutShort(at + 10, (short) (corner + 3));
            at += 12;
        } else for (long quad : order) {
            int corner = (int) quad * 4;
            MemoryUtil.memPutInt(at, corner + 2);
            MemoryUtil.memPutInt(at + 4, corner);
            MemoryUtil.memPutInt(at + 8, corner + 1);
            MemoryUtil.memPutInt(at + 12, corner);
            MemoryUtil.memPutInt(at + 16, corner + 2);
            MemoryUtil.memPutInt(at + 20, corner + 3);
            at += 24;
        }
        to.position(to.position() + order.length * 6 * type.bytes);
        return true;
    }

    /** The place of each quad in its low half, or null. Equal quads keep their order. */
    static long[] order(CompactVectorArray middles, VertexSorting sorting) {
        boolean distance = sorting == VertexSorting.DISTANCE_TO_ORIGIN;
        if (!distance && sorting != VertexSorting.ORTHOGRAPHIC_Z) return null;
        var order = new long[middles.size()];
        var middle = new Vector3f();
        for (int quad = 0; quad < order.length; quad++) order[quad] = key(distance ? middles.get(quad, middle).distanceSquared(0, 0, 0) : -middles.getZ(quad), quad);
        Arrays.sort(order);
        return order;
    }

    /** Smaller for a greater distance, and for the lower of two places with the same one. */
    public static long key(float distance, int place) {
        int bits = Float.floatToIntBits(distance);
        return (long) ~(bits ^ bits >> 31 & 0x7fffffff) << 32 | place;
    }
}
