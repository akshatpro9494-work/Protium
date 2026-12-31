package dev.unifiedrenderer.integration.far;

import dev.unifiedrenderer.integration.plain.PlainFar;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs.MeshBinding;

import java.util.List;

/** Terrain of four by four chunks, which is built at once. Of the render thread. */
final class FarArea {
    static final int CHUNKS = 4;

    /** The mesh of one section, for the look with a shader pack or for the one without. */
    record Tile(MeshBinding shaded, PlainFar.Tile plain) {
        boolean stored() { return shaded != null ? shaded.stored() != null : plain.stored(); }

        void close() {
            if (shaded != null) shaded.close();
            else plain.close();
        }
    }

    /** Two by two chunks. Either the game's sections show them, or this does. */
    static final class Group {
        /** In units of two chunks. */
        final int x, z;
        List<Tile> tiles = List.of();
        /** Whether the game's sections are complete here. */
        boolean near;
        /** Since when the game has all chunks for it, and when one of its visible sections was last missing; 0 for never. */
        long loaded, missed;
        /** Whether one of its sections was seen since. */
        boolean seen;

        Group(int x, int z) {
            this.x = x;
            this.z = z;
        }

        void unloaded() {
            near = seen = false;
            loaded = 0;
        }
    }

    /** What a worker made of it. */
    record Built(FarArea area, int scale, long started, List<List<Tile>> groups, int bottom, int top) {
        void close() { for (var tiles : groups) tiles.forEach(Tile::close); }

        boolean stored() {
            for (var tiles : groups) for (var tile : tiles) if (!tile.stored()) return false;
            return true;
        }
    }

    /** In units of four chunks. */
    final int x, z;
    final Group[] groups = new Group[4];
    /** 0 while nothing is built. */
    int scale;
    /** The lowest and highest block of the built terrain. */
    int bottom, top;
    /** Built, but not yet in video memory. */
    Built next;
    boolean building, changed, closed;
    /** Counts the times it was built, so that two versions in memory never take each other's place. */
    int turn;
    long builtAt;
    /** When it was last in the view of a zoom; 0 for never. */
    long zoomed;
    /** From the camera to its nearest point and its middle, in chunks. */
    double nearest, middle;

    FarArea(int x, int z) {
        this.x = x;
        this.z = z;
        for (int i = 0; i < 4; i++) groups[i] = new Group(2 * x + (i & 1), 2 * z + (i >> 1));
    }

    void measure(double chunkX, double chunkZ) {
        double left = x * CHUNKS - chunkX, back = z * CHUNKS - chunkZ;
        double dx = Math.max(0, Math.max(left, -left - CHUNKS)), dz = Math.max(0, Math.max(back, -back - CHUNKS));
        nearest = Math.sqrt(dx * dx + dz * dz);
        double mx = left + CHUNKS / 2.0, mz = back + CHUNKS / 2.0;
        middle = Math.sqrt(mx * mx + mz * mz);
    }

    /** Whether the game shows all of it. */
    boolean near() { return groups[0].near && groups[1].near && groups[2].near && groups[3].near; }

    void close() {
        closed = true;
        if (next != null) next.close();
        next = null;
        for (var group : groups) {
            group.tiles.forEach(Tile::close);
            group.tiles = List.of();
        }
        scale = 0;
    }
}
