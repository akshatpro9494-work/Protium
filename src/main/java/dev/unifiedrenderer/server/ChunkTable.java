package dev.unifiedrenderer.server;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.Arrays;

/**
 * The loaded chunks the server thread asked for since the game last forgot its own four. The game searches those four one by one and
 * goes through its chunk holders for every other chunk; here a chunk is found with one look. Holds only chunks for which the game has
 * already done everything it does on a request, so that a hit leaves nothing out.
 */
public final class ChunkTable {
    public interface Owner { ChunkTable unifiedRenderer$chunks(); }

    private static final int SIDE = 32;

    private final Thread server;
    private final long[] places = new long[SIDE * SIDE];
    private final LevelChunk[] chunks = new LevelChunk[SIDE * SIDE];
    private boolean used = true;

    public ChunkTable(Thread server) {
        this.server = server;
        clear();
    }

    /** The chunk, or null where the game itself has to be asked. */
    public LevelChunk get(int x, int z) {
        int slot = slot(x, z);
        return places[slot] == ChunkPos.pack(x, z) && Thread.currentThread() == server ? chunks[slot] : null;
    }

    public void put(int x, int z, LevelChunk chunk) {
        int slot = slot(x, z);
        places[slot] = ChunkPos.pack(x, z);
        chunks[slot] = chunk;
        used = true;
    }

    public void clear() {
        if (!used) return;
        Arrays.fill(places, ChunkPos.INVALID_CHUNK_POS);
        Arrays.fill(chunks, null);
        used = false;
    }

    private static int slot(int x, int z) { return (x & SIDE - 1) + (z & SIDE - 1) * SIDE; }
}
