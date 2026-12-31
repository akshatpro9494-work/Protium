package dev.unifiedrenderer.integration.features.connected;

/** Which tile of a set shows which connections, by the layouts of the OptiFine format. Neighbors are as the texture lies on the face. */
final class Layouts {
    static final int LEFT = 1, DOWN_LEFT = 2, DOWN = 4, DOWN_RIGHT = 8, RIGHT = 16, UP_RIGHT = 32, UP = 64, UP_LEFT = 128, SIDES = LEFT | DOWN | RIGHT | UP;

    /** The connections that each of the 47 tiles is drawn for. */
    private static final int[] CONNECTIONS = {
            0, 16, 17, 1, 20, 5, 84, 21, 117, 93, 215, 245,
            4, 28, 31, 7, 80, 65, 81, 69, 213, 87, 95, 125,
            68, 124, 255, 199, 92, 23, 116, 29, 247, 253, 119, 221,
            64, 112, 241, 193, 113, 197, 209, 71, 223, 127, 85};
    private static final byte[] TILES = new byte[256];
    /** The tile of 17 for each set of covered sides: left 1, down 2, right 4, up 8. Opposite sides alone take two tiles. */
    private static final byte[] EDGES = {-1, 9, 1, 4, 7, -1, 3, 5, 15, 11, -1, 6, 10, 13, 12, 8};

    static {
        var tiles = new java.util.HashMap<Integer, Integer>();
        for (int tile = 0; tile < CONNECTIONS.length; tile++) tiles.put(CONNECTIONS[tile], tile);
        for (int neighbors = 0; neighbors < 256; neighbors++) TILES[neighbors] = tiles.get(visible(neighbors)).byteValue();
    }

    private Layouts() {}

    /** A corner only shows between two connected sides. */
    static int visible(int neighbors) {
        for (int corner = DOWN_LEFT; corner <= UP_LEFT; corner <<= 2) {
            int sides = corner >> 1 | (corner == UP_LEFT ? LEFT : corner << 1);
            if ((neighbors & sides) != sides) neighbors &= ~corner;
        }
        return neighbors;
    }

    static int connected(int neighbors) { return TILES[neighbors]; }

    static int connections(int tile) { return CONNECTIONS[tile]; }

    /** One of five tiles for a quarter of the face: alone, all around, up and down, left and right, all but the corner. */
    static int compact(int neighbors, boolean right, boolean down) {
        boolean beside = (neighbors & (right ? RIGHT : LEFT)) != 0, above = (neighbors & (down ? DOWN : UP)) != 0;
        if (!beside) return above ? 2 : 0;
        if (!above) return 3;
        return (neighbors & (down ? right ? DOWN_RIGHT : DOWN_LEFT : right ? UP_RIGHT : UP_LEFT)) != 0 ? 1 : 4;
    }

    /** One of four tiles in a row: the first, in between, the last, alone. */
    static int row(boolean before, boolean after) { return before ? after ? 1 : 2 : after ? 0 : 3; }

    /** The tiles of 17, as bits, that let what lies around spill over the edges of a face. */
    static int spill(int neighbors) {
        int sides = (neighbors & LEFT) != 0 ? 1 : 0;
        if ((neighbors & DOWN) != 0) sides |= 2;
        if ((neighbors & RIGHT) != 0) sides |= 4;
        if ((neighbors & UP) != 0) sides |= 8;
        int tiles = sides == 5 ? 1 << EDGES[1] | 1 << EDGES[4] : sides == 10 ? 1 << EDGES[2] | 1 << EDGES[8] : sides == 0 ? 0 : 1 << EDGES[sides];
        if ((neighbors & DOWN_RIGHT) != 0 && (sides & 6) == 0) tiles |= 1;
        if ((neighbors & DOWN_LEFT) != 0 && (sides & 3) == 0) tiles |= 1 << 2;
        if ((neighbors & UP_RIGHT) != 0 && (sides & 12) == 0) tiles |= 1 << 14;
        if ((neighbors & UP_LEFT) != 0 && (sides & 9) == 0) tiles |= 1 << 16;
        return tiles;
    }

    /** @param face in the order of the game: down, up, north, south, west, east */
    static int repeated(int face, int x, int y, int z, int width, int height) {
        int across = switch (face) { case 2 -> -x - 1; case 4 -> z; case 5 -> -z - 1; default -> x; };
        int along = switch (face) { case 0 -> -z - 1; case 1 -> z; default -> -y; };
        return Math.floorMod(along, height) * width + Math.floorMod(across, width);
    }

    /** Even, and different for places close to each other. */
    static int chance(int x, int y, int z, int face, int loops) {
        long mixed = x * 0x9E3779B97F4A7C15L ^ Long.rotateLeft(y * 0xC2B2AE3D27D4EB4FL, 21) ^ Long.rotateLeft(z * 0x165667B19E3779F9L, 42) ^ face * 0xD6E8FEB86659FD93L;
        for (int i = 0; i <= loops; i++) {
            mixed = (mixed ^ mixed >>> 30) * 0xBF58476D1CE4E5B9L;
            mixed = (mixed ^ mixed >>> 27) * 0x94D049BB133111EBL;
            mixed ^= mixed >>> 31;
        }
        return (int) (mixed >>> 33);
    }

    /** @param sums the weights added up, null when all count the same */
    static int weighted(int chance, int count, int[] sums) {
        if (sums == null) return chance % count;
        int at = chance % sums[count - 1], tile = 0;
        while (at >= sums[tile]) tile++;
        return tile;
    }
}
