package dev.unifiedrenderer.integration.far;

import dev.unifiedrenderer.integration.mixin.features.ChunkMapAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Chunks of a world on this computer, wherever the player is: from the server if it has them loaded, else straight from the
 * save, and what nobody has seen yet the server generates. The game's own loading is neither used nor changed.
 */
final class FarChunks {
    /** Several neighbors need each chunk within a short time. */
    private static final int KEPT = 700;
    /** Generating keeps the processor busy, so only this many chunks at a time. */
    private static final int GENERATED_AT_ONCE = 24;
    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** The server may give up a chunk while it is busy with others. */
    private static final int TRIES = 6;

    private record Request(long pos, CompletableFuture<SavedChunk> result, int tries) {}

    private final ServerLevel level;
    private final Executor workers;
    private final PalettedContainerFactory containers;
    private final Long2ObjectLinkedOpenHashMap<CompletableFuture<SavedChunk>> chunks = new Long2ObjectLinkedOpenHashMap<>();
    private final Queue<Request> toGenerate = new ArrayDeque<>();
    private final LongOpenHashSet refused = new LongOpenHashSet();
    private int generating;
    private volatile boolean closed;
    long read, copied, generated, failed, again;

    FarChunks(ServerLevel level, Executor workers) {
        this.level = level;
        this.workers = workers;
        containers = PalettedContainerFactory.create(level.registryAccess());
    }

    /** @param generate whether the server may make it if it does not exist; without it such a chunk is {@link SavedChunk#MISSING} */
    synchronized CompletableFuture<SavedChunk> chunk(int x, int z, boolean generate) {
        long pos = ChunkPos.pack(x, z);
        var known = chunks.getAndMoveToLast(pos);
        if (known != null && !(generate && known.isDone() && known.join() == SavedChunk.MISSING && !refused.contains(pos))) return known;
        var chunk = new CompletableFuture<SavedChunk>();
        chunks.putAndMoveToLast(pos, chunk);
        if (chunks.size() > KEPT) chunks.removeFirst();
        workers.execute(() -> load(x, z, generate, chunk));
        return chunk;
    }

    /** It changed: the next one who asks gets it anew. */
    synchronized void forget(long pos) { chunks.remove(pos); }

    private void load(int x, int z, boolean generate, CompletableFuture<SavedChunk> result) {
        if (closed) {
            result.complete(SavedChunk.MISSING);
            return;
        }
        try {
            var loaded = loaded(x, z);
            if (loaded != null) {
                copied++;
                result.complete(loaded);
                return;
            }
            level.getChunkSource().chunkMap.read(new ChunkPos(x, z)).whenCompleteAsync((tag, failure) -> {
                var chunk = failure != null || closed ? null : parse(tag);
                if (chunk != null) {
                    read++;
                    result.complete(chunk);
                } else if (generate && !closed) generate(ChunkPos.pack(x, z), result);
                else result.complete(SavedChunk.MISSING);
            }, workers);
        } catch (RuntimeException | LinkageError wrong) {
            fail(result, wrong);
        }
    }

    /** Null when it is not finished, or from another version: the server has to look after it then. */
    private SavedChunk parse(Optional<CompoundTag> saved) {
        if (saved.isEmpty()) return null;
        try {
            var tag = saved.get();
            if (tag.getIntOr("DataVersion", 0) != SharedConstants.getCurrentVersion().dataVersion().version()) return null;
            var data = SerializableChunkData.parse(level, containers, tag);
            return data == null || !data.chunkStatus().isOrAfter(ChunkStatus.FULL) || !data.lightCorrect() ? null : SavedChunk.of(level, data);
        } catch (RuntimeException damaged) {
            return null;
        }
    }

    private synchronized void generate(long pos, CompletableFuture<SavedChunk> result) {
        toGenerate.add(new Request(pos, result, 0));
        generateNext();
    }

    private synchronized void generateNext() {
        while (generating < GENERATED_AT_ONCE && !toGenerate.isEmpty()) {
            var next = toGenerate.remove();
            if (closed || level.getServer().isStopped()) {
                next.result.complete(SavedChunk.MISSING);
                continue;
            }
            generating++;
            onServer(() -> make(next));
        }
    }

    /**
     * For the server's thread, as long as the server runs. One that stops lets everybody run such work on a thread of their own, in the
     * middle of what it does itself: it then ends before the world is saved. Nobody needs this work any more by then.
     */
    private void onServer(Runnable work) {
        var server = level.getServer();
        server.schedule(server.wrapRunnable(() -> { if (!server.isStopped()) work.run(); }));
    }

    /** On the server's thread. The ticket keeps the chunk until it is copied. */
    private void make(Request request) {
        var source = level.getChunkSource();
        var at = ChunkPos.unpack(request.pos);
        CompletableFuture<?> made;
        try { made = source.addTicketAndLoadWithRadius(TICKET, at, 0); }
        catch (RuntimeException | LinkageError wrong) { made = CompletableFuture.failedFuture(wrong); }
        made.whenCompleteAsync((unused, failure) -> {
            try {
                boolean ending = closed || level.getServer().isStopped();
                var chunk = failure != null || ending ? null : loaded(at.x(), at.z());
                if (ending) request.result.complete(SavedChunk.MISSING);
                else if (chunk != null) {
                    generated++;
                    request.result.complete(chunk);
                } else if (request.tries < TRIES) {
                    again++;
                    synchronized (this) { toGenerate.add(new Request(request.pos, request.result, request.tries + 1)); }
                } else {
                    synchronized (this) { refused.add(request.pos); }
                    fail(request.result, failure != null ? failure : new IllegalStateException("The server does not make chunk " + at));
                }
            } catch (RuntimeException | LinkageError wrong) {
                fail(request.result, wrong);
            } finally {
                onServer(() -> source.removeTicketWithRadius(TICKET, at, 0));
                synchronized (this) { generating--; }
                generateNext();
            }
        }, workers);
    }

    /** From the server's memory, or null. */
    private SavedChunk loaded(int x, int z) {
        var holder = ((ChunkMapAccess) level.getChunkSource().chunkMap).unifiedRenderer$visible(ChunkPos.pack(x, z));
        var chunk = holder == null ? null : holder.getChunkIfPresent(ChunkStatus.FULL);
        for (int attempt = 1; chunk != null; attempt++) {
            try { return SavedChunk.of(level, chunk); }
            catch (RuntimeException changing) {
                // The server changed it at that moment.
                if (attempt == 3) throw changing;
            }
        }
        return null;
    }

    private void fail(CompletableFuture<SavedChunk> result, Throwable wrong) {
        if (failed++ == 0) LoggerFactory.getLogger("protium").warn("A chunk for distant terrain could not be read", wrong);
        result.complete(SavedChunk.MISSING);
    }

    synchronized void close() {
        closed = true;
        toGenerate.forEach(request -> request.result.complete(SavedChunk.MISSING));
        toGenerate.clear();
        chunks.clear();
    }
}
