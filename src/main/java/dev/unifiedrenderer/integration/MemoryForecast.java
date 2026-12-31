package dev.unifiedrenderer.integration;

/**
 * From which render distance on the terrain will probably not fit on the graphics card. Terrain takes nearly the same for each
 * further chunk; the table is what flights over mountains and forest at 2560x1440 needed. Other land needs more or less.
 */
public final class MemoryForecast {
    private static final int[] DISTANCES = {8, 12, 16, 32};
    /** In MB, what this mod and the game store of the terrain: with a shader pack, and without one. */
    private static final int[] SHADERS = {576, 960, 1408, 3328}, PLAIN = {384, 384, 384, 768};
    /** In KB for each chunk of distant terrain: in full detail, with two and with four blocks as one. */
    private static final int[] FAR_SHADERS = {290, 70, 25}, FAR_PLAIN = {140, 35, 14};
    /** Distant terrain is kept this far into what the game shows, so that each can take over from the other. */
    private static final int OVERLAP = 9;
    static final int SHORTEST = 2;

    /** Which part of the distance the game loads, and how detailed the rest is. */
    interface Distant {
        int near(int distance);
        /** 1, 2 or 4 blocks as one. */
        int scale(int distance);
    }

    private MemoryForecast() {}

    static long terrainBytes(int distance, boolean shaders) {
        var measured = shaders ? SHADERS : PLAIN;
        int last = DISTANCES.length - 1, i = 1;
        while (i < last && distance > DISTANCES[i]) i++;
        double step = (measured[i] - measured[i - 1]) / (double) (DISTANCES[i] - DISTANCES[i - 1]);
        return (long) Math.max(0, measured[i] + (distance - DISTANCES[i]) * step) << 20;
    }

    /**
     * Each is a render distance, or 0 when that does not happen.
     *
     * @param moves where terrain begins to move to RAM; @param noMemory where RAM may not hold that either
     * @param ends  where distant terrain begins to find no room, and then reaches less far
     */
    public record Outlook(int moves, int noMemory, int ends) {
        static final Outlook FINE = new Outlook(0, 0, 0);

        /** For the player, or empty when there is nothing to know. */
        public String text() {
            if (ends != 0) return "From about " + ends + " chunks on, distant terrain may not fit on the graphics card. It then ends earlier.";
            if (moves == 0) return "";
            return "From about " + moves + " chunks on, terrain may not fit on the graphics card. It then moves to RAM, and the game may get slower."
                    + (noMemory == 0 ? "" : noMemory == moves ? " There is hardly any free RAM for it." : " From about " + noMemory + " on, the free RAM may not be enough either.");
        }

        /** One chunk more or less is not worth a new text. */
        public boolean like(Outlook other) { return like(moves, other.moves) && like(noMemory, other.noMemory) && like(ends, other.ends); }

        private static boolean like(int one, int other) { return one == other || one != 0 && other != 0 && Math.abs(one - other) == 1; }
    }

    /** @param room what terrain may take on the card; @param memory what it may take in RAM */
    static Outlook outlook(long room, long memory, boolean shaders, int longest, Distant distant) {
        int from = crowdedFrom(room, shaders, longest, distant);
        if (from == 0) return Outlook.FINE;
        // Only what the game itself loads can move to RAM.
        if (from > distant.near(from)) return new Outlook(0, 0, from);
        int noMemory = crowdedFrom(room + Math.max(0, memory), shaders, distant.near(longest), distant);
        return new Outlook(from, noMemory, 0);
    }

    /** @param room what terrain may take; @return the first distance up to {@code longest} that needs more, or 0 */
    static int crowdedFrom(long room, boolean shaders, int longest, Distant distant) {
        long beyond = 0;
        for (int distance = SHORTEST; distance <= longest; distance++) {
            int near = distant.near(distance);
            if (distance > near) {
                if (beyond == 0) for (int kept = Math.max(1, near - OVERLAP + 1); kept <= near; kept++) beyond += ringBytes(kept, distant.scale(kept), shaders);
                beyond += ringBytes(distance, distant.scale(distance), shaders);
            }
            if (terrainBytes(near, shaders) + beyond > room) return distance;
        }
        return 0;
    }

    /** All chunks that lie {@code distance} away. */
    private static long ringBytes(int distance, int scale, boolean shaders) {
        return (long) (2 * Math.PI * (distance - .5) * (shaders ? FAR_SHADERS : FAR_PLAIN)[scale >> 1]) << 10;
    }
}
