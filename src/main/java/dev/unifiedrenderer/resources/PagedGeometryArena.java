package dev.unifiedrenderer.resources;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.LongFunction;

/**
 * Sub-allocates ranges of equal-sized elements from pages that are created on demand and released when empty.
 * {@code P} is the caller's storage for one page, usually a GPU buffer. Not thread safe; the caller decides when a freed
 * range is no longer read by the GPU.
 */
public final class PagedGeometryArena<P> implements AutoCloseable {
    private static final class Page<P> {
        final P storage;
        final SharedGeometryArena ranges;
        boolean leaving;

        Page(P storage, long capacity) {
            this.storage = storage;
            ranges = new SharedGeometryArena(capacity);
        }
    }

    /** One live range. {@code first} and {@code count} are in elements of its page. */
    public static final class Slot<P> {
        private final Page<P> page;
        private final SharedGeometryArena.Allocation range;
        private boolean freed;

        private Slot(Page<P> page, SharedGeometryArena.Allocation range) {
            this.page = page;
            this.range = range;
        }

        public P storage() { return page.storage; }
        public long first() { return range.offset(); }
        public long count() { return range.size(); }
    }

    public record Usage(int pages, long capacity, long live, long peakLive, long allocations) {}

    private final long pageCapacity, maxCapacity;
    private final LongFunction<P> create;
    private final Consumer<P> release;
    private final List<Page<P>> pages = new ArrayList<>();
    private long capacity, live, peakLive, allocations;
    private boolean closed;

    public PagedGeometryArena(long pageCapacity, long maxCapacity, LongFunction<P> create, Consumer<P> release) {
        if (pageCapacity <= 0 || maxCapacity < pageCapacity) throw new IllegalArgumentException("Invalid arena capacity");
        this.pageCapacity = pageCapacity;
        this.maxCapacity = maxCapacity;
        this.create = Objects.requireNonNull(create);
        this.release = Objects.requireNonNull(release);
    }

    /**
     * Empty when the range would exceed the arena's bound or the caller has no storage for another page, which it says with
     * null. A range larger than a page gets a page of its own size.
     */
    public Optional<Slot<P>> allocate(long count) {
        if (closed) throw new IllegalStateException("The geometry arena is closed");
        if (count <= 0) throw new IllegalArgumentException("A range needs at least one element");
        for (var page : pages) {
            if (page.leaving) continue;
            var range = page.ranges.tryAllocate(count, 1);
            if (range.isPresent()) return Optional.of(slot(page, range.orElseThrow()));
        }
        long size = Math.max(pageCapacity, count);
        if (size > maxCapacity - capacity) return Optional.empty();
        var storage = create.apply(size);
        if (storage == null) return Optional.empty();
        var page = new Page<>(storage, size);
        pages.add(page);
        capacity += size;
        return Optional.of(slot(page, page.ranges.tryAllocate(count, 1).orElseThrow()));
    }

    private Slot<P> slot(Page<P> page, SharedGeometryArena.Allocation range) {
        live += range.size();
        peakLive = Math.max(peakLive, live);
        allocations++;
        return new Slot<>(page, range);
    }

    /** Returns a range the GPU has finished with. Freeing into a closed arena does nothing. */
    public void free(Slot<P> slot) {
        if (closed) return;
        if (slot.freed) throw new IllegalStateException("The geometry range was freed twice");
        slot.freed = true;
        var page = slot.page;
        page.ranges.retire(slot.range, 0);
        live -= slot.range.size();
        allocations--;
        // Keep one page so a world that empties and refills does not recreate its storage.
        if ((pages.size() > 1 || page.leaving) && page.ranges.empty()) {
            pages.remove(page);
            capacity -= page.ranges.accounting().capacityBytes();
            release.accept(page.storage);
        }
    }

    /**
     * Gives nothing more from the page with the least in it, so that it goes with its last range. The caller moves those.
     *
     * @return the storage of that page, or empty when there is none left to give up
     */
    public Optional<P> leave() {
        Page<P> least = null;
        for (var page : pages)
            if (!page.leaving && (least == null || page.ranges.accounting().liveBytes() < least.ranges.accounting().liveBytes())) least = page;
        if (least == null) return Optional.empty();
        if (least.ranges.empty()) {
            pages.remove(least);
            capacity -= least.ranges.accounting().capacityBytes();
            release.accept(least.storage);
        } else least.leaving = true;
        return Optional.of(least.storage);
    }

    /** Takes {@link #leave} back for pages that still have ranges. */
    public void stay() { for (var page : pages) page.leaving = false; }

    public Usage usage() { return new Usage(pages.size(), capacity, live, peakLive, allocations); }

    @Override public void close() {
        if (closed) return;
        closed = true;
        pages.forEach(page -> release.accept(page.storage));
        pages.clear();
    }
}
