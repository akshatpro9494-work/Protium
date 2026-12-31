package dev.unifiedrenderer.integration.scene;

import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.HalfTransparentBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.material.FluidState;

/** Source-fluid surface exposure for the isolated Iris-compatible terrain shadow mesh. */
final class ShadowFluidTopExposure {
    private static final int RADIUS = 2;
    private static final int WIDTH = 2 * RADIUS + 1;
    private static final int CENTER = RADIUS * WIDTH + RADIUS;

    enum Exposure {
        HIDDEN, FRONT, BOTH;

        boolean includes(boolean reverseFace) {
            return this == BOTH || this == FRONT && !reverseFace;
        }
    }

    record Column(boolean solid, boolean source, boolean solidAbove, boolean sourceAbove, boolean overlayAbove) {}

    @FunctionalInterface
    interface Neighborhood {
        Column at(int x, int z);
    }

    private ShadowFluidTopExposure() {}

    static Exposure capture(BlockAndTintGetter world, BlockPos origin, FluidState fluid) {
        var type = fluid.getType();
        var position = new BlockPos.MutableBlockPos();
        return resolve((x, z) -> {
            var here = world.getBlockState(position.setWithOffset(origin, x, 0, z));
            var above = world.getBlockState(position.setWithOffset(origin, x, 1, z));
            var cover = above.getBlock();
            return new Column(here.isSolidRender(), here.getFluidState().isSourceOfType(type), above.isSolidRender(),
                    above.getFluidState().isSourceOfType(type), cover instanceof HalfTransparentBlock || cover instanceof LeavesBlock);
        });
    }

    static Exposure resolve(Neighborhood neighborhood) {
        var visited = new boolean[WIDTH * WIDTH];
        var queue = new int[visited.length];
        visited[CENTER] = true;
        queue[0] = CENTER;
        int tail = 1;
        var exposure = Exposure.HIDDEN;
        for (int head = 0; head < tail; head++) {
            int index = queue[head];
            int x = index % WIDTH, z = index / WIDTH;
            var column = neighborhood.at(x - RADIUS, z - RADIUS);
            if (column.solid()) continue;
            if (!column.sourceAbove() && !column.solidAbove()) {
                if (!column.overlayAbove()) return Exposure.BOTH;
                exposure = Exposure.FRONT;
            }
            if (!column.source()) {
                exposure = Exposure.FRONT;
                continue;
            }
            if (column.sourceAbove()) continue;
            if (x > 0) tail = enqueue(queue, visited, tail, index - 1);
            if (x < WIDTH - 1) tail = enqueue(queue, visited, tail, index + 1);
            if (z > 0) tail = enqueue(queue, visited, tail, index - WIDTH);
            if (z < WIDTH - 1) tail = enqueue(queue, visited, tail, index + WIDTH);
        }
        return exposure;
    }

    private static int enqueue(int[] queue, boolean[] visited, int tail, int index) {
        if (visited[index]) return tail;
        visited[index] = true;
        queue[tail] = index;
        return tail + 1;
    }
}
