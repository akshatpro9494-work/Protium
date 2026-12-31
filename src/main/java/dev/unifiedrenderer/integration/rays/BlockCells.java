package dev.unifiedrenderer.integration.rays;

import java.util.Arrays;

/**
 * The surfaces of a section's blocks as whole cells, for rays that follow a shader pack's grid of blocks. A cell is
 * {@link #SURE} when a full block fills it, {@link #HOLEY} when the grid has it but its texture may let a ray through, as leaves
 * do, and {@link #OPEN} when only the graphics card knows whether the grid has it. Every cell that the grid could have is in
 * here. Between two sure cells there is no face; the others have all of theirs, so that a ray which passes them meets what is behind.
 *
 * <p>Not thread safe. One object serves many sections.
 */
public final class BlockCells {
    /** Cells of a section and one more on each side: a pack may put a block into the cell below it. */
    static final int SIDE = 18;
    public static final int OPEN = 1, HOLEY = 2, SURE = 3;
    /** By kind, the sure ones first, and then by axis: the order of the geometries in a structure. */
    public static final int GROUPS = 9;
    private static final int BITS = 5, MASK = 31;

    private final byte[] cells = new byte[SIDE * SIDE * SIDE];
    private final byte[] faces = new byte[SIDE * SIDE];
    private int[] found = new int[256];
    private int count;
    private boolean empty = true;

    /** @param x of the block in its section, from -1 to 16 */
    public void add(int x, int y, int z, int kind) {
        int at = index(x + 1, y + 1, z + 1);
        cells[at] = (byte) Math.max(cells[at], kind);
        empty = false;
    }

    private static int index(int x, int y, int z) { return (y * SIDE + z) * SIDE + x; }

    /** The faces of all cells since the last call, sorted by group, as few rectangles as a simple search finds. */
    public int[] faces() {
        if (empty) return new int[0];
        count = 0;
        for (int group = 0; group < GROUPS; group++) for (int plane = 0; plane <= SIDE; plane++) plane(group, plane);
        Arrays.fill(cells, (byte) 0);
        empty = true;
        return Arrays.copyOf(found, count);
    }

    private int cell(int axis, int along, int u, int v) {
        if (along < 0 || along == SIDE) return 0;
        return cells[axis == 0 ? index(along, u, v) : axis == 1 ? index(u, along, v) : index(u, v, along)];
    }

    private void plane(int group, int plane) {
        int axis = group % 3, kind = SURE - group / 3;
        boolean any = false;
        for (int v = 0, at = 0; v < SIDE; v++) for (int u = 0; u < SIDE; u++, at++) {
            int before = cell(axis, plane - 1, u, v), after = cell(axis, plane, u, v);
            boolean face = Math.max(before, after) == kind && (kind != SURE || before != after);
            faces[at] = face ? (byte) 1 : 0;
            any |= face;
        }
        if (!any) return;
        for (int v = 0; v < SIDE; v++) for (int u = 0; u < SIDE; u++) {
            if (faces[v * SIDE + u] == 0) continue;
            int endU = u + 1, endV = v + 1;
            while (endU < SIDE && faces[v * SIDE + endU] != 0) endU++;
            grow: while (endV < SIDE) {
                for (int i = u; i < endU; i++) if (faces[endV * SIDE + i] == 0) break grow;
                endV++;
            }
            for (int row = v; row < endV; row++) Arrays.fill(faces, row * SIDE + u, row * SIDE + endU, (byte) 0);
            if (count == found.length) found = Arrays.copyOf(found, count * 2);
            found[count++] = group << 5 * BITS | plane << 4 * BITS | u << 3 * BITS | v << 2 * BITS | endU << BITS | endV;
        }
    }

    static int group(int face) { return face >>> 5 * BITS; }

    /** One coordinate of a corner, in blocks from the section's own corner. */
    static int coordinate(int face, int corner, int axis) {
        int group = group(face) % 3;
        if (axis == group) return (face >>> 4 * BITS & MASK) - 1;
        // The second pair of corners has the larger v, the second and third corner the larger u.
        boolean first = axis == (group == 0 ? 1 : 0), end = first ? corner == 1 || corner == 2 : corner >= 2;
        return (first ? end ? face >>> BITS & MASK : face >>> 3 * BITS & MASK : end ? face & MASK : face >>> 2 * BITS & MASK) - 1;
    }
}
