package dev.unifiedrenderer.integration;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Keeps the compiled programs of the latest pack configuration in memory, so leaving a world or reloading resources does
 * not compile them again. A request first names its inputs by content; only different content is compiled. A newer request
 * abandons an older one unless both want the same. Work runs on background threads; every method belongs to one thread.
 */
final class ProgramLibrary<S, P> implements AutoCloseable {
    interface Key<S> { String of(S source) throws IOException; }
    /** {@code checkpoint} throws once the result is no longer wanted; run it between programs. */
    interface Compiler<S, P> { P compile(S source, Runnable checkpoint) throws IOException; }

    /** {@code programs} is null when the cached ones already match {@code key}. */
    private record Result<P>(String key, P programs) {}

    private final class Job {
        volatile boolean cancelled;
        final Job earlier;
        final CompletableFuture<String> content;
        final CompletableFuture<Result<P>> result;

        Job(S source, String cached, Job earlier) {
            this.earlier = earlier;
            content = CompletableFuture.supplyAsync(() -> {
                try { return key.of(source); }
                catch (IOException failure) { throw new CompletionException(failure); }
            });
            result = content.thenApplyAsync(found -> {
                try {
                    if (earlier != null) {
                        if (found.equals(earlier.content.exceptionally(failure -> null).join())) return earlier.result.join();
                        earlier.cancel();
                    }
                    return new Result<>(found, found.equals(cached) ? null : Objects.requireNonNull(compiler.compile(source, this::checkpoint)));
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                }
            });
        }

        void cancel() {
            cancelled = true;
            if (earlier != null) earlier.cancel();
        }

        void checkpoint() { if (cancelled) throw new CancellationException("A newer request replaced this one"); }
    }

    private final Key<S> key;
    private final Compiler<S, P> compiler;
    private Job running;
    private String current;
    private P programs;
    private int compiled;

    ProgramLibrary(Key<S> key, Compiler<S, P> compiler) {
        this.key = key;
        this.compiler = compiler;
    }

    void request(S source) {
        running = new Job(source, current, running);
    }

    boolean requested() { return running != null || programs != null; }

    /** The programs of the latest request, or null while it is still worked on. Throws what stopped it, and forgets the others. */
    P ready() {
        if (running == null) return programs;
        if (!running.result.isDone()) return null;
        var job = running;
        running = null;
        var cached = programs;
        var cachedKey = current;
        programs = null;
        current = null;
        var result = job.result.join();
        current = result.key();
        programs = result.programs();
        if (programs != null) compiled++;
        else if (current.equals(cachedKey)) programs = cached;
        return programs;
    }

    /** How many sets were compiled; a request that found the cached one still right adds none. */
    int compiled() { return compiled; }

    /** Waits a few seconds at most for abandoned work, so the process does not end in the middle of a native compiler. */
    @Override public void close() {
        var last = running;
        running = null;
        programs = null;
        current = null;
        if (last == null) return;
        last.cancel();
        try { last.result.get(5, TimeUnit.SECONDS); }
        catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
        catch (java.util.concurrent.ExecutionException | TimeoutException | CancellationException ignored) { }
    }
}
