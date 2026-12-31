package dev.unifiedrenderer.integration.entities;

/**
 * Whether solid blocks hide a box completely. Never says so when a part of the box could be seen: it looks for one layer of blocks
 * between the eye and the box in which every block is solid that a line from the eye to any point of the box passes through. Where
 * two walls hide a box only together, its halves are tested. A box may be hidden without being found.
 */
public final class HiddenBox {
    /** The blocks of the terrain that is on the screen. */
    public interface Blocks { boolean solid(int x, int y, int z); }

    /** How often a box is halved, layers tried for each part, and blocks walked through on the way to it. */
    private static final int HALVINGS = 3, LAYERS = 4, STEPS = 256;

    private final Blocks blocks;
    private final double[] eye = new double[3], low = new double[3], high = new double[3];
    /** How far the eye may really be from {@link #eye}, and how near to it surfaces may be cut off. */
    private double spread, near;
    private boolean usable;

    public HiddenBox(Blocks blocks) { this.blocks = blocks; }

    /**
     * @param spread how far the walk animation may move the eye in any direction
     * @param near   the distance to the farthest corner of the near plane
     */
    public void look(double x, double y, double z, double spread, double near) {
        eye[0] = x;
        eye[1] = y;
        eye[2] = z;
        this.spread = spread;
        this.near = near + spread;
        // The faces inside of a wall are not drawn. An eye that is in one, or cuts its surface open, looks through it.
        usable = !anySolid(x - this.near, y - this.near, z - this.near, x + this.near, y + this.near, z + this.near);
    }

    public boolean hidden(double lowX, double lowY, double lowZ, double highX, double highY, double highZ) {
        if (!usable) return false;
        low[0] = lowX;
        low[1] = lowY;
        low[2] = lowZ;
        high[0] = highX;
        high[1] = highY;
        high[2] = highZ;
        for (int axis = 0; axis < 3; axis++) if (eye[axis] + near < low[axis] || eye[axis] - near > high[axis]) return hidden(HALVINGS);
        return false;
    }

    /** The part between {@link #low} and {@link #high}. */
    private boolean hidden(int halvings) {
        int found = behindOneLayer();
        if (found != 0) return found > 0;
        if (halvings == 0) return false;
        int axis = 0;
        for (int i = 1; i < 3; i++) if (high[i] - low[i] > high[axis] - low[axis]) axis = i;
        double from = low[axis], to = high[axis], middle = (from + to) / 2;
        high[axis] = middle;
        boolean hidden = hidden(halvings - 1);
        high[axis] = to;
        if (!hidden) return false;
        low[axis] = middle;
        hidden = hidden(halvings - 1);
        low[axis] = from;
        return hidden;
    }

    /** Walks from the eye to the middle of the part. @return 1 hidden, -1 its middle can be seen, 0 neither is certain */
    private int behindOneLayer() {
        double x = (low[0] + high[0]) / 2 - eye[0], y = (low[1] + high[1]) / 2 - eye[1], z = (low[2] + high[2]) / 2 - eye[2];
        int blockX = floor(eye[0]), blockY = floor(eye[1]), blockZ = floor(eye[2]);
        int stepX = x < 0 ? -1 : 1, stepY = y < 0 ? -1 : 1, stepZ = z < 0 ? -1 : 1;
        // Shares of the way: from one border between blocks to the next, and to the first.
        double lengthX = x == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / x), lengthY = y == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / y), lengthZ = z == 0 ? Double.POSITIVE_INFINITY : Math.abs(1 / z);
        double nextX = x == 0 ? Double.POSITIVE_INFINITY : (x < 0 ? eye[0] - blockX : blockX + 1 - eye[0]) * lengthX;
        double nextY = y == 0 ? Double.POSITIVE_INFINITY : (y < 0 ? eye[1] - blockY : blockY + 1 - eye[1]) * lengthY;
        double nextZ = z == 0 ? Double.POSITIVE_INFINITY : (z < 0 ? eye[2] - blockZ : blockZ + 1 - eye[2]) * lengthZ;
        int layers = 0;
        for (int i = 0; i < STEPS; i++) {
            int axis;
            if (nextX < nextY && nextX < nextZ) {
                if (nextX >= 1) break;
                blockX += stepX;
                nextX += lengthX;
                axis = 0;
            } else if (nextY < nextZ) {
                if (nextY >= 1) break;
                blockY += stepY;
                nextY += lengthY;
                axis = 1;
            } else {
                if (nextZ >= 1) break;
                blockZ += stepZ;
                nextZ += lengthZ;
                axis = 2;
            }
            if (!blocks.solid(blockX, blockY, blockZ)) continue;
            if (axis == 0 ? covers(0, blockX, stepX) : axis == 1 ? covers(1, blockY, stepY) : covers(2, blockZ, stepZ)) return 1;
            if (++layers == LAYERS) return 0;
        }
        return layers == 0 ? -1 : 0;
    }

    /** Whether all lines to the part enter solid blocks through the side of this layer that faces the eye. */
    private boolean covers(int axis, int layer, int step) {
        // Along the axis, away from the eye.
        double plane = step > 0 ? layer - eye[axis] : eye[axis] - layer - 1;
        double from = step > 0 ? low[axis] - eye[axis] : eye[axis] - high[axis], to = step > 0 ? high[axis] - eye[axis] : eye[axis] - low[axis];
        if (plane < near || from < plane) return false;
        // How far along the lines the layer comes, for the nearest and the farthest point and the eye moved either way.
        double most = (plane + spread) / (from + spread), least = (plane - spread) / (to - spread);
        int a = axis == 0 ? 1 : 0, b = axis == 2 ? 1 : 2;
        int lowA = floor(least(a, least, most)), highA = floor(most(a, least, most)), lowB = floor(least(b, least, most)), highB = floor(most(b, least, most));
        for (int i = lowA; i <= highA; i++) for (int k = lowB; k <= highB; k++)
            if (!(axis == 0 ? blocks.solid(layer, i, k) : axis == 1 ? blocks.solid(i, layer, k) : blocks.solid(i, k, layer))) return false;
        return true;
    }

    private double least(int axis, double least, double most) {
        double from = eye[axis] - spread, way = low[axis] - from;
        return from + way * (way < 0 ? most : least) - 1e-6;
    }

    private double most(int axis, double least, double most) {
        double from = eye[axis] + spread, way = high[axis] - from;
        return from + way * (way < 0 ? least : most) + 1e-6;
    }

    private boolean anySolid(double lowX, double lowY, double lowZ, double highX, double highY, double highZ) {
        for (int x = floor(lowX); x <= floor(highX); x++) for (int y = floor(lowY); y <= floor(highY); y++) for (int z = floor(lowZ); z <= floor(highZ); z++)
            if (blocks.solid(x, y, z)) return true;
        return false;
    }

    private static int floor(double value) { return (int) Math.floor(value); }
}
