package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import it.unimi.dsi.fastutil.ints.IntConsumer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 32-bit indices for consecutive quads, grown as needed. Vulkan takes flat inputs from the first corner of a triangle, OpenGL
 * from the last. So each triangle of the game's order 0 1 2, 2 3 0 is turned until flat inputs come from the corner that
 * Iris's come from. Winding and diagonal stay.
 */
public final class QuadIndices implements AutoCloseable {
    private static final int[] CORNERS = {2, 0, 1, 0, 2, 3};
    private static final int SMALLEST = 1024;
    private VulkanGpuBuffer buffer;
    private int quads;

    /** @param indices as many as one draw reads, six for each quad */
    VulkanGpuBuffer holding(int indices) {
        int needed = Math.ceilDiv(indices, CORNERS.length);
        if (needed <= quads) return buffer;
        close();
        quads = Math.max(SMALLEST, Integer.highestOneBit(needed) << 1);
        buffer = (VulkanGpuBuffer) RenderSystem.getDevice().createBuffer(() -> "Unified quad indices",
                GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_MAP_WRITE, (long) quads * CORNERS.length * Integer.BYTES);
        try (var mapping = buffer.map(false, true)) {
            var data = mapping.data().order(ByteOrder.LITTLE_ENDIAN);
            for (int quad = 0; quad < quads; quad++) write(quad, data::putInt);
        }
        return buffer;
    }

    /** One quad, as the 16-bit indices of the passes that cover the whole screen. */
    static byte[] single() {
        var data = ByteBuffer.allocate(CORNERS.length * Short.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        write(0, corner -> data.putShort((short) corner));
        return data.array();
    }

    static void write(int quad, IntConsumer indices) {
        for (int corner : CORNERS) indices.accept(quad * 4 + corner);
    }

    /** Turns the triangles the game writes the same way. */
    public static IntConsumer turned(IntConsumer indices) {
        return new IntConsumer() {
            private int first, second, count;

            @Override public void accept(int index) {
                switch (count++ % 3) {
                    case 0 -> first = index;
                    case 1 -> second = index;
                    default -> {
                        indices.accept(index);
                        indices.accept(first);
                        indices.accept(second);
                    }
                }
            }
        };
    }

    /** The buffer goes once no submitted frame reads it. */
    @Override public void close() {
        if (buffer != null) buffer.close();
        buffer = null;
        quads = 0;
    }
}
