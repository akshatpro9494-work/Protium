package dev.unifiedrenderer.server;

import it.unimi.dsi.fastutil.doubles.DoubleArrayList;
import it.unimi.dsi.fastutil.doubles.DoubleList;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BitSetDiscreteVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.VoxelShape;

/** A whole block at its place in the world. Is what the game gets when it moves its cube there, but knows how far something can go towards it without a search. */
public final class PlacedCube extends VoxelShape {
    private static final double EPSILON = 1e-7;
    private static final DiscreteVoxelShape FULL = new BitSetDiscreteVoxelShape(1, 1, 1);

    static { FULL.fill(0, 0, 0); }

    private final double x, y, z;

    public PlacedCube(int x, int y, int z) {
        super(FULL);
        this.x = x;
        this.y = y;
        this.z = z;
    }

    @Override public DoubleList getCoords(Direction.Axis axis) {
        double from = axis.choose(x, y, z);
        return DoubleArrayList.wrap(new double[] {from, from + 1});
    }

    @Override public double collide(Direction.Axis axis, AABB box, double distance) {
        if (Math.abs(distance) < EPSILON) return 0;
        for (var side : Direction.Axis.VALUES) {
            double from = side.choose(x, y, z);
            if (side != axis && (box.min(side) + EPSILON >= from + 1 || box.max(side) - EPSILON < from)) return distance;
        }
        double from = axis.choose(x, y, z);
        if (distance > 0) {
            double end = box.max(axis), room = from - end;
            return end - EPSILON < from && room >= -EPSILON ? Math.min(distance, room) : distance;
        }
        double end = box.min(axis), room = from + 1 - end;
        return end + EPSILON >= from + 1 && room <= EPSILON ? Math.max(distance, room) : distance;
    }
}
