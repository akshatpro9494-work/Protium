package dev.unifiedrenderer.integration;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/** One compile of a pack. Its pieces run side by side; those that an earlier compile stored are not made again. */
final class ProgramWork implements AutoCloseable {
    interface Task<T> { T run() throws IOException; }

    /** Each one needs some hundred megabytes at most. The game waits for them, so they do not stand back. */
    private static final int THREADS = Math.clamp(Runtime.getRuntime().availableProcessors() * 2 / 3, 2, 12);
    private static final AtomicInteger started = new AtomicInteger(), finished = new AtomicInteger();

    private final Map<String, Object> stored;
    private final Map<String, Object> made = new ConcurrentHashMap<>();
    private final Runnable checkpoint;
    private final ExecutorService threads = Executors.newFixedThreadPool(THREADS, work -> {
        var thread = new Thread(work, "Protium shaders");
        thread.setDaemon(true);
        return thread;
    });
    private static final Object NOTHING = new Object();

    /** @param checkpoint throws once nobody wants the result any more */
    ProgramWork(Map<String, Object> stored, Runnable checkpoint) {
        this.stored = stored;
        this.checkpoint = checkpoint;
        started.set(0);
        finished.set(0);
    }

    @SuppressWarnings("unchecked")
    <T> CompletableFuture<T> piece(String name, Task<T> task) {
        if (stored.containsKey(name)) return CompletableFuture.completedFuture((T) stored.get(name));
        started.incrementAndGet();
        return CompletableFuture.supplyAsync(() -> {
            checkpoint.run();
            try {
                var result = task.run();
                made.put(name, result == null ? NOTHING : result);
                finished.incrementAndGet();
                return result;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }, threads);
    }

    /** Waits for a piece; what stopped it comes out as it was. */
    static <T> T get(CompletableFuture<T> piece) throws IOException {
        try { return piece.join(); }
        catch (CompletionException failure) {
            switch (failure.getCause()) {
                case UncheckedIOException wrapped -> throw wrapped.getCause();
                case CancellationException cancelled -> throw cancelled;
                case RuntimeException wrong -> throw wrong;
                case Error wrong -> throw wrong;
                default -> throw failure;
            }
        }
    }

    boolean anythingNew() { return !made.isEmpty(); }

    /** Everything that this compile consists of. */
    Map<String, Object> pieces() {
        var all = new java.util.HashMap<>(stored);
        made.forEach((name, piece) -> all.put(name, piece == NOTHING ? null : piece));
        return all;
    }

    /** From 0 to 1, for the compile that runs now. */
    static float progress() {
        int whole = started.get();
        return whole == 0 ? 0 : (float) finished.get() / whole;
    }

    @Override public void close() { threads.shutdownNow(); }
}
