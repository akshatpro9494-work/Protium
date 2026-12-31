package dev.unifiedrenderer.integration;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/** Render-thread owner of exact-size COPY_DST | MAP_READ diagnostic buffers. */
final class DiagnosticReadbacks<T> implements AutoCloseable {
    private final Map<Long, ArrayDeque<T>> idle = new HashMap<>();
    private final Map<T, Long> pending = new IdentityHashMap<>();
    private final Set<T> owned = Collections.newSetFromMap(new IdentityHashMap<>());
    private final LongFunction<T> allocate;
    private final Consumer<T> destroy;
    private long allocatedBytes, exportedBytes, exports, reuse;
    private boolean closed;

    DiagnosticReadbacks(LongFunction<T> allocate, Consumer<T> destroy) {
        this.allocate = allocate;
        this.destroy = destroy;
    }

    T acquire(long bytes) {
        if (closed || bytes <= 0) throw new IllegalStateException("Invalid diagnostic buffer request");
        var available = idle.computeIfAbsent(bytes, ignored -> new ArrayDeque<>());
        T buffer = available.pollFirst();
        if (buffer == null) {
            buffer = allocate.apply(bytes);
            if (buffer == null || !owned.add(buffer)) throw new IllegalStateException("Duplicate diagnostic allocation");
            allocatedBytes += bytes;
        } else {
            reuse++;
        }
        if (pending.put(buffer, bytes) != null) throw new IllegalStateException("Diagnostic buffer still in flight");
        return buffer;
    }

    // Release only after the frame fence, successful export and unmap.
    void exported(T buffer) {
        Long bytes = pending.remove(buffer);
        if (bytes == null) throw new IllegalStateException("Unowned or already exported diagnostic buffer");
        idle.get(bytes).addLast(buffer);
        exports++;
        exportedBytes += bytes;
    }

    Map<String, Long> receipt() {
        if (closed || !pending.isEmpty() || exports != owned.size() + reuse)
            throw new IllegalStateException("Incomplete diagnostic exports");
        return Map.of("allocations", (long) owned.size(), "allocatedBytes", allocatedBytes,
                "exports", exports, "exportedBytes", exportedBytes, "reuse", reuse);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        // Game-owned buffers queue destruction, including outstanding copies on abort.
        owned.forEach(destroy);
        owned.clear();
        pending.clear();
        idle.clear();
    }
}
