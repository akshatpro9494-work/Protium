package dev.unifiedrenderer.resources;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * Thread-safe offset allocator for one externally owned geometry buffer.
 * This class reserves byte ranges only; it does not allocate Vulkan memory.
 * All timeline values must belong to the same monotonically increasing timeline.
 */
public final class SharedGeometryArena {
    private final long capacity;
    private final NavigableMap<Long, Long> free = new TreeMap<>();
    private final Map<Long, Entry> entries = new HashMap<>();
    private final NavigableMap<Long, List<Entry>> pending = new TreeMap<>();
    private long nextId = 1;
    private long completedValue;
    private long liveBytes;
    private long retiredBytes;
    private long liveCount;
    private long retiredCount;

    public SharedGeometryArena(long capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("Geometry arena capacity must be positive");
        }
        this.capacity = capacity;
        free.put(0L, capacity);
    }

    /** Opaque, non-reusable identity. Reading its offset does not prove it is live. */
    public static final class Allocation {
        private final SharedGeometryArena owner;
        private final long id;
        private final long offset;
        private final long size;
        private final long alignment;

        private Allocation(SharedGeometryArena owner, long id, long offset, long size, long alignment) {
            this.owner = owner;
            this.id = id;
            this.offset = offset;
            this.size = size;
            this.alignment = alignment;
        }

        public long id() { return id; }
        public long offset() { return offset; }
        public long size() { return size; }
        public long alignment() { return alignment; }
    }

    /** Values are a consistent instant in time; pending ranges still consume capacity. */
    public record Accounting(long capacityBytes, long liveBytes, long retiredBytes,
                             long freeBytes, long largestFreeRangeBytes,
                             long liveAllocations, long retiredAllocations,
                             long completedTimelineValue) {
        public long reservedBytes() { return liveBytes + retiredBytes; }
    }

    private static final class Entry {
        final Allocation allocation;
        boolean retired;

        Entry(Allocation allocation) { this.allocation = allocation; }
    }

    /**
     * Deterministic first fit. Empty means capacity or fragmentation prevents a fit.
     * Alignment must be a positive power of two. No state changes on a failed fit.
     */
    public synchronized Optional<Allocation> tryAllocate(long size, long alignment) {
        if (size <= 0) {
            throw new IllegalArgumentException("Allocation size must be positive");
        }
        if (alignment <= 0 || (alignment & (alignment - 1)) != 0) {
            throw new IllegalArgumentException("Alignment must be a positive power of two");
        }
        if (nextId <= 0) {
            throw new IllegalStateException("Allocation identity space exhausted; create a new arena");
        }
        for (var range : free.entrySet()) {
            long start = range.getKey();
            long length = range.getValue();
            long remainder = start & (alignment - 1);
            long padding = remainder == 0 ? 0 : alignment - remainder;
            // Subtraction before addition avoids overflow even near Long.MAX_VALUE.
            if (padding > length || size > length - padding) {
                continue;
            }
            long offset = start + padding;
            long suffix = length - padding - size;
            free.remove(start);
            if (padding != 0) {
                free.put(start, padding);
            }
            if (suffix != 0) {
                free.put(offset + size, suffix);
            }
            Allocation allocation = new Allocation(this, nextId++, offset, size, alignment);
            entries.put(allocation.id, new Entry(allocation));
            liveBytes += size;
            liveCount++;
            return Optional.of(allocation);
        }
        return Optional.empty();
    }

    /** Rejects retired, already released, foreign, and null handles. */
    public synchronized void requireLive(Allocation allocation) {
        liveEntry(allocation);
    }

    /**
     * Removes an allocation from future use. Its bytes remain reserved until the
     * completed timeline reaches lastUseValue. The caller must include every
     * raster, upload and acceleration-structure reader in that last-use value.
     * Values already completed (including zero for never-submitted work) free immediately.
     */
    public synchronized void retire(Allocation allocation, long lastUseValue) {
        if (lastUseValue < 0) {
            throw new IllegalArgumentException("Last-use timeline value must be nonnegative");
        }
        Entry entry = liveEntry(allocation);
        entry.retired = true;
        liveBytes -= allocation.size;
        liveCount--;
        retiredBytes += allocation.size;
        retiredCount++;
        if (lastUseValue <= completedValue) {
            release(entry);
        } else {
            pending.computeIfAbsent(lastUseValue, ignored -> new ArrayList<>()).add(entry);
        }
    }

    /**
     * Releases completed retirements; a repeated observation is allowed, regression is not.
     * The supplied value must be an actual completion query, never a submitted value.
     * Returns the number of bytes released by this observation.
     */
    public synchronized long markCompleted(long value) {
        if (value < completedValue) {
            throw new IllegalArgumentException("Completed timeline must not regress from "
                    + completedValue + " to " + value);
        }
        long before = retiredBytes;
        completedValue = value;
        while (!pending.isEmpty() && pending.firstKey() <= value) {
            for (Entry entry : pending.pollFirstEntry().getValue()) {
                release(entry);
            }
        }
        return before - retiredBytes;
    }

    /** Cheap, unlike {@link #accounting()}, which walks all free ranges. */
    public synchronized boolean empty() { return liveCount == 0; }

    public synchronized Accounting accounting() {
        long largest = 0;
        for (long size : free.values()) {
            largest = Math.max(largest, size);
        }
        return new Accounting(capacity, liveBytes, retiredBytes,
                capacity - liveBytes - retiredBytes, largest,
                liveCount, retiredCount, completedValue);
    }

    private Entry liveEntry(Allocation allocation) {
        Objects.requireNonNull(allocation, "allocation");
        if (allocation.owner != this) {
            throw new IllegalArgumentException("Allocation belongs to another geometry arena");
        }
        Entry entry = entries.get(allocation.id);
        if (entry == null || entry.allocation != allocation || entry.retired) {
            throw new IllegalStateException("Allocation " + allocation.id + " is retired or released");
        }
        return entry;
    }

    private void release(Entry entry) {
        Allocation allocation = entry.allocation;
        entries.remove(allocation.id);
        retiredBytes -= allocation.size;
        retiredCount--;
        long start = allocation.offset;
        long length = allocation.size;
        var previous = free.lowerEntry(start);
        if (previous != null && previous.getKey() + previous.getValue() == start) {
            start = previous.getKey();
            length += previous.getValue();
            free.remove(previous.getKey());
        }
        var next = free.ceilingEntry(start);
        if (next != null && start + length == next.getKey()) {
            length += next.getValue();
            free.remove(next.getKey());
        }
        free.put(start, length);
    }
}
