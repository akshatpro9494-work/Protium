package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.compiler.TerrainMeshShader;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Orders the quads of one section and layer for {@link TerrainMeshShader}: by {@link QuadGroups group}, and within a group by
 * place, so that the few quads of a cluster are neighbours. Quads of one block keep their order. Each cluster gets the box
 * around its quads. One object serves all layers of a section.
 */
public final class TerrainClusters {
    /** Steps of the box per block; it reaches from {@link #ORIGIN} over 32 blocks. */
    private static final int STEPS = 8, ORIGIN = -8;

    private long[] keys = new long[256];
    private int[] places = new int[256];
    /** Lowest and highest corner of each quad, in steps. */
    private byte[] boxes = new byte[256 * 6];
    private final int size;
    private int count;

    /** @param size quads in a cluster */
    public TerrainClusters(int size) { this.size = size; }

    public void clear() { count = 0; }

    public void add(int group, float[] x, float[] y, float[] z) {
        if (count == keys.length) {
            keys = Arrays.copyOf(keys, count * 2);
            boxes = Arrays.copyOf(boxes, count * 2 * 6);
        }
        int at = count * 6;
        box(at, x);
        box(at + 1, y);
        box(at + 2, z);
        keys[count] = (long) group << 44 | (long) (spread(block(at)) | spread(block(at + 1)) << 1 | spread(block(at + 2)) << 2) << 32 | count;
        count++;
    }

    private void box(int at, float[] values) {
        // In 64 bits the sum is exact, so rounding cannot leave a corner outside.
        double low = Math.min(Math.min(values[0], values[1]), Math.min(values[2], values[3]));
        double high = Math.max(Math.max(values[0], values[1]), Math.max(values[2], values[3]));
        boxes[at] = (byte) Math.clamp((int) Math.floor((low - ORIGIN) * STEPS), 0, 255);
        boxes[at + 3] = (byte) Math.clamp((int) Math.ceil((high - ORIGIN) * STEPS), 0, 255);
    }

    /** The block a quad starts in; what lies outside of the section counts to its edge. */
    private int block(int at) { return Math.clamp((boxes[at] & 255) / STEPS + ORIGIN, 0, 15); }

    /** Puts two empty bits between the four bits of {@code value}. */
    private static int spread(int value) { return value & 1 | (value & 2) << 2 | (value & 4) << 4 | (value & 8) << 6; }

    /** @return where each quad goes, valid until the next call; the array may be longer than the number of quads */
    public int[] places() {
        Arrays.sort(keys, 0, count);
        if (places.length < count) places = new int[keys.length];
        for (int place = 0; place < count; place++) places[(int) keys[place]] = place;
        return places;
    }

    /** After {@link #places}: {@link TerrainMeshShader#BOX_BYTES} for each cluster, low and high corner, then whether a shader may move it. */
    public byte[] boxes() {
        var result = ByteBuffer.allocate((count + size - 1) / size * TerrainMeshShader.BOX_BYTES)
                .order(ByteOrder.LITTLE_ENDIAN);
        for (int first = 0; first < count; first += size) {
            for (int side = 0; side < 6; side++) {
                int bound = side < 3 ? 255 : 0;
                for (int place = first; place < Math.min(count, first + size); place++) {
                    int value = boxes[(int) keys[place] * 6 + side] & 255;
                    bound = side < 3 ? Math.min(bound, value) : Math.max(bound, value);
                }
                result.put((byte) bound);
            }
            boolean moves = false;
            for (int place = first; place < Math.min(count, first + size); place++) moves |= !QuadGroups.solid((int) (keys[place] >> 44));
            result.putShort((short) (moves ? 1 : 0));
        }
        return result.array();
    }
}
