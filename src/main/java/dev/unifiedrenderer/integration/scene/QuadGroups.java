package dev.unifiedrenderer.integration.scene;

import org.lwjgl.system.MemoryUtil;

/**
 * The quads of one section and layer, ordered by where they point: +X, +Y, +Z, -X, -Y, -Z, each first those of solid cubes and
 * then those of other blocks, and at the end all that lie along no axis. A group whose quads all point away from the camera is
 * not drawn. Within a group the quads keep their order, so overlays stay on top of what they cover.
 */
public final class QuadGroups {
    public static final int COUNT = 13, REST = COUNT - 1;
    /** Blocks that walking and hurting may move the eye away from the camera, with room to spare. */
    private static final float EYE = 0.5f;
    /** Room for what plants do next to the player. */
    private static final float NEAR = 4;
    /** From the middle of a section to its corner. */
    private static final float RADIUS = 14;

    private final int[] first = new int[COUNT + 1];
    /** The plane of each group that is the first to be seen: the lowest for quads that point up an axis, else the highest. */
    private final float[] plane = new float[REST];

    public QuadGroups() {
        for (int group = 0; group < REST; group++) plane[group] = up(group) ? Float.POSITIVE_INFINITY : Float.NEGATIVE_INFINITY;
    }

    private static int axis(int group) { return group / 2 % 3; }
    private static boolean up(int group) { return group < 6; }
    /** Whether the quads of a group belong to solid cubes, which no shader waves. */
    static boolean solid(int group) { return group != REST && (group & 1) == 0; }

    /** @return the group of a quad with these corners, whose front is on the side of the normal */
    public static int group(float[] x, float[] y, float[] z, float normalX, float normalY, float normalZ, boolean solid) {
        int axis = flat(x) && Math.abs(normalX) > 0.9f ? 0 : flat(y) && Math.abs(normalY) > 0.9f ? 1 : flat(z) && Math.abs(normalZ) > 0.9f ? 2 : -1;
        if (axis < 0) return REST;
        boolean up = (axis == 0 ? normalX : axis == 1 ? normalY : normalZ) > 0;
        return ((up ? 0 : 3) + axis) * 2 + (solid ? 0 : 1);
    }

    private static boolean flat(float[] values) { return values[0] == values[1] && values[1] == values[2] && values[2] == values[3]; }

    /** Counts a quad of {@code group}; {@link #seal} follows after the last one. */
    public void count(int group, float[] x, float[] y, float[] z) {
        first[group + 1]++;
        if (group == REST) return;
        float at = (axis(group) == 0 ? x : axis(group) == 1 ? y : z)[0];
        plane[group] = up(group) ? Math.min(plane[group], at) : Math.max(plane[group], at);
    }

    /** The groups follow each other in the order of their numbers. */
    public void seal() {
        for (int group = 0; group < COUNT; group++) first[group + 1] += first[group];
    }

    public int first(int group) { return first[group]; }
    public int end(int group) { return first[group + 1]; }

    /** Size of the flat form: the end of each group and then the planes. */
    public static final int FLAT_BYTES = 4 * (COUNT + REST);

    /** Writes the flat form, for tables outside of the Java heap. */
    public void write(long at) {
        for (int group = 0; group < COUNT; group++) MemoryUtil.memPutInt(at + 4 * group, first[group + 1]);
        for (int group = 0; group < REST; group++) MemoryUtil.memPutFloat(at + 4 * (COUNT + group), plane[group]);
    }

    public static int end(long flat, int group) { return MemoryUtil.memGetInt(flat + 4 * group); }

    /** As {@link #visible(double, double, double, float)} for a game shader, which moves nothing; includes empty groups. */
    public static int visibleFlat(long flat, float x, float y, float z) {
        long at = flat + 4 * COUNT;
        int result = 1 << REST;
        if (x > MemoryUtil.memGetFloat(at) - EYE) result |= 1;
        if (x > MemoryUtil.memGetFloat(at + 4) - NEAR) result |= 1 << 1;
        if (y > MemoryUtil.memGetFloat(at + 8) - EYE) result |= 1 << 2;
        if (y > MemoryUtil.memGetFloat(at + 12) - NEAR) result |= 1 << 3;
        if (z > MemoryUtil.memGetFloat(at + 16) - EYE) result |= 1 << 4;
        if (z > MemoryUtil.memGetFloat(at + 20) - NEAR) result |= 1 << 5;
        if (x < MemoryUtil.memGetFloat(at + 24) + EYE) result |= 1 << 6;
        if (x < MemoryUtil.memGetFloat(at + 28) + NEAR) result |= 1 << 7;
        if (y < MemoryUtil.memGetFloat(at + 32) + EYE) result |= 1 << 8;
        if (y < MemoryUtil.memGetFloat(at + 36) + NEAR) result |= 1 << 9;
        if (z < MemoryUtil.memGetFloat(at + 40) + EYE) result |= 1 << 10;
        if (z < MemoryUtil.memGetFloat(at + 44) + NEAR) result |= 1 << 11;
        return result;
    }

    /**
     * The groups that may show their front, one bit each.
     *
     * @param x    the camera relative to the origin of the section
     * @param tilt the slope by which the shader may turn a quad of a block that is not a solid cube
     */
    public int visible(double x, double y, double z, float tilt) {
        double loose = tilt == Float.POSITIVE_INFINITY ? Double.POSITIVE_INFINITY
                : NEAR + tilt * (Math.sqrt((x - 8) * (x - 8) + (y - 8) * (y - 8) + (z - 8) * (z - 8)) + RADIUS);
        int result = 1 << REST;
        for (int group = 0; group < REST; group++) {
            if (first[group] == first[group + 1]) continue;
            double at = axis(group) == 0 ? x : axis(group) == 1 ? y : z;
            double before = up(group) ? at - plane[group] : plane[group] - at;
            if (before > -(solid(group) ? EYE : loose)) result |= 1 << group;
        }
        return result;
    }
}
