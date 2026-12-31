package dev.unifiedrenderer.resources;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/**
 * Bump allocator for data that lives for one frame. Chunks used by a frame leave with {@link #endFrame()} and come back
 * through {@link #recycle} once nothing reads them, so a steady workload allocates nothing after its first few frames.
 * Chunks idle for {@code idleFrames} frames are released, except for the ones made by {@link #reserve}.
 */
public final class FrameChunks<B> {
    /** A range inside {@code storage}. */
    public record Range<B>(B storage, long offset) {}
    public record Usage(int chunks, long bytes, long created, long released, long peakFrameBytes) {}

    private static final class Chunk<B> {
        final B storage;
        final long size;
        long used, lastFrame;

        Chunk(B storage, long size) { this.storage = storage; this.size = size; }
    }

    /** The chunks of one finished frame. */
    public static final class Finished<B> {
        private final List<Chunk<B>> chunks;
        private Finished(List<Chunk<B>> chunks) { this.chunks = chunks; }
        public boolean isEmpty() { return chunks.isEmpty(); }
    }

    private final long chunkSize;
    private final int idleFrames;
    private final LongFunction<B> create;
    private final Consumer<B> release;
    private final List<Chunk<B>> active = new ArrayList<>(), pending = new ArrayList<>(), free = new ArrayList<>();
    private long frame, created, released, bytes, frameBytes, peakFrameBytes;
    private int kept;
    private boolean closed;

    public FrameChunks(long chunkSize, int idleFrames, LongFunction<B> create, Consumer<B> release) {
        if (chunkSize <= 0 || idleFrames < 1) throw new IllegalArgumentException("Invalid frame chunk policy");
        this.chunkSize = chunkSize;
        this.idleFrames = idleFrames;
        this.create = create;
        this.release = release;
    }

    public Range<B> allocate(long size, long alignment) {
        if (closed) throw new IllegalStateException("Frame chunks are closed");
        if (size <= 0 || alignment <= 0 || Long.bitCount(alignment) != 1) throw new IllegalArgumentException("Invalid frame range");
        frameBytes += size;
        for (var chunk : active) {
            long offset = chunk.used + alignment - 1 & -alignment;
            if (offset > chunk.size - size) continue;
            chunk.used = offset + size;
            return new Range<>(chunk.storage, offset);
        }
        var chunk = take(size);
        active.add(chunk);
        chunk.used = size;
        return new Range<>(chunk.storage, 0);
    }

    private Chunk<B> take(long size) {
        // Smallest fit, so one large frame does not keep every later frame on oversized chunks; the latest of equals, so spares go idle.
        int best = -1;
        for (int i = 0; i < free.size(); i++)
            if (free.get(i).size >= size && (best < 0 || free.get(i).size <= free.get(best).size)) best = i;
        if (best >= 0) return free.remove(best);
        return make(size <= chunkSize ? chunkSize : Math.max(size, Long.highestOneBit(size) << 1));
    }

    private Chunk<B> make(long capacity) {
        var chunk = new Chunk<>(create.apply(capacity), capacity);
        created++;
        bytes += capacity;
        return chunk;
    }

    /** Makes that many chunks now. From then on so many stay, however long they are idle. */
    public void reserve(int chunks) {
        if (closed) throw new IllegalStateException("Frame chunks are closed");
        kept = chunks;
        while (created - released < chunks) free.add(make(chunkSize));
    }

    /** Ends the frame. The caller passes the result to {@link #recycle} when the frame's last reader is done. */
    public Finished<B> endFrame() {
        frame++;
        peakFrameBytes = Math.max(peakFrameBytes, frameBytes);
        frameBytes = 0;
        var finished = new Finished<>(List.copyOf(active));
        for (var chunk : active) { chunk.used = 0; chunk.lastFrame = frame; }
        pending.addAll(active);
        active.clear();
        free.removeIf(chunk -> {
            if (frame - chunk.lastFrame < idleFrames || created - released <= kept) return false;
            release(chunk);
            return true;
        });
        return finished;
    }

    /** Does nothing after {@link #close()}, which has already released the chunks. */
    public void recycle(Finished<B> finished) {
        if (closed) return;
        for (var chunk : finished.chunks) {
            if (!pending.remove(chunk)) throw new IllegalStateException("Frame chunk recycled twice");
            free.add(chunk);
        }
    }

    private void release(Chunk<B> chunk) {
        released++;
        bytes -= chunk.size;
        release.accept(chunk.storage);
    }

    public Usage usage() { return new Usage(Math.toIntExact(created - released), bytes, created, released, peakFrameBytes); }

    /** Releases every chunk. {@code release} must wait for readers itself, as closing a game buffer does. */
    public void close() {
        if (closed) return;
        closed = true;
        for (var chunks : List.of(active, pending, free)) {
            chunks.forEach(this::release);
            chunks.clear();
        }
    }
}
