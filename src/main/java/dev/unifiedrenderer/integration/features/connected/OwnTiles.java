package dev.unifiedrenderer.integration.features.connected;

/** Makes the tiles of connected glass and bookshelves out of their normal texture, whatever resource pack it comes from. */
final class OwnTiles {
    private OwnTiles() {}

    /**
     * How wide the frame of a glass texture is: up to where the columns look like the middle.
     *
     * @param pixels ARGB, row by row
     */
    static int frame(int[] pixels, int size) {
        int widest = Math.max(1, size / 5), usual = Math.max(1, size / 16);
        int middle = column(pixels, size, size / 2), edge = column(pixels, size, 0);
        if (unlike(edge, middle) < 24) return usual;
        for (int x = 1; x <= widest; x++) if (unlike(column(pixels, size, x), middle) * 3 < unlike(edge, middle)) return x;
        return usual;
    }

    /** The color that most of a column has around the middle of its height. */
    private static int column(int[] pixels, int size, int x) {
        int best = 0, most = 0;
        for (int y = size / 4; y < size - size / 4; y++) {
            int color = pixels[y * size + x], count = 0;
            for (int other = size / 4; other < size - size / 4; other++) if (unlike(pixels[other * size + x], color) < 16) count++;
            if (count > most) {
                most = count;
                best = color;
            }
        }
        return best;
    }

    private static int unlike(int a, int b) {
        int seen = Math.abs((a >>> 24) - (b >>> 24));
        if (Math.max(a >>> 24, b >>> 24) > 0) for (int shift = 0; shift < 24; shift += 8) seen += Math.abs((a >> shift & 255) * (a >>> 24) - (b >> shift & 255) * (b >>> 24)) / 255;
        return seen;
    }

    /** The texture without its frame at the sides that connect: what is just inside of it goes on to the edge. */
    static int[] tile(int[] pixels, int size, int frame, int neighbors) {
        var tile = new int[pixels.length];
        boolean left = (neighbors & Layouts.LEFT) != 0, right = (neighbors & Layouts.RIGHT) != 0, up = (neighbors & Layouts.UP) != 0, down = (neighbors & Layouts.DOWN) != 0;
        int last = size - 1 - frame;
        for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) {
            boolean toLeft = left && x < frame, toRight = right && x > last, toTop = up && y < frame, toBottom = down && y > last;
            int corner = toLeft ? toTop ? Layouts.UP_LEFT : toBottom ? Layouts.DOWN_LEFT : 0 : toRight ? toTop ? Layouts.UP_RIGHT : toBottom ? Layouts.DOWN_RIGHT : 0 : 0;
            boolean stays = corner != 0 && (neighbors & corner) == 0;
            int fromX = stays ? x : toLeft ? frame : toRight ? last : x, fromY = stays ? y : toTop ? frame : toBottom ? last : y;
            tile[y * size + x] = pixels[fromY * size + fromX];
        }
        return tile;
    }

    /** The connections of a tile of the two layouts in use. */
    static int neighbors(Rule.Method method, int tile) {
        return switch (method) {
            case CONNECTED -> Layouts.connections(tile);
            case COMPACT -> switch (tile) { case 1 -> 255; case 2 -> Layouts.UP | Layouts.DOWN; case 3 -> Layouts.LEFT | Layouts.RIGHT; case 4 -> Layouts.SIDES; default -> 0; };
            case HORIZONTAL -> switch (tile) { case 0 -> Layouts.RIGHT; case 1 -> Layouts.LEFT | Layouts.RIGHT; case 2 -> Layouts.LEFT; default -> 0; };
            default -> throw new IllegalArgumentException(method.name());
        };
    }
}
