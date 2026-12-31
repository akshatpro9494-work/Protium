package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.unifiedrenderer.integration.scene.ResidentTerrainLayout;
import dev.unifiedrenderer.resources.PagedGeometryArena;
import dev.unifiedrenderer.resources.PagedGeometryArena.Slot;

import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.LongSupplier;

/**
 * The pages that terrain lies in: on the card, and in the computer's memory once the card is full. Both can be drawn from.
 * Ranges are counted in quads.
 */
final class TerrainPages implements AutoCloseable {
    private static final long PAGE_QUADS = VideoMemory.PAGE_BYTES / ResidentTerrainLayout.QUAD_BYTES;
    /** The bound where the driver does not tell how much memory is free. */
    private static final long BLIND_BUDGET_BYTES = 2048L << 20;

    private final PagedGeometryArena<VulkanGpuBuffer> card, computer;
    /** The next page in the computer's memory. */
    private final SparePage spare;
    private VulkanGpuBuffer leaving;

    /**
     * @param create makes a page from its usage and its size in bytes
     * @param kept   how much of the card stays free for others, such as the coming renderer
     */
    TerrainPages(int usage, BiFunction<Integer, Long, VulkanGpuBuffer> create, LongSupplier kept) {
        spare = new SparePage("Unified terrain page", usage, PAGE_QUADS * ResidentTerrainLayout.QUAD_BYTES, true);
        card = new PagedGeometryArena<>(PAGE_QUADS, VideoMemory.known() ? Long.MAX_VALUE : BLIND_BUDGET_BYTES / ResidentTerrainLayout.QUAD_BYTES, quads -> {
            long bytes = quads * ResidentTerrainLayout.QUAD_BYTES;
            return VideoMemory.fits(bytes + kept.getAsLong()) ? create.apply(usage, bytes) : null;
        }, page -> {
            if (page == leaving) leaving = null;
            page.close();
        });
        computer = new PagedGeometryArena<>(PAGE_QUADS, Long.MAX_VALUE, quads -> {
            long bytes = quads * ResidentTerrainLayout.QUAD_BYTES;
            if (!spare.is(usage, bytes)) return Offload.fits(bytes, true) ? create.apply(usage | Offload.USAGE, bytes) : null;
            var page = spare.take();
            if (page != null) spare.prepare();
            return page;
        }, GpuBuffer::close);
    }

    /** Null when neither has room. */
    Slot<VulkanGpuBuffer> allocate(long quads) {
        var slot = allocate(quads, true);
        return slot != null ? slot : allocate(quads, false);
    }

    Slot<VulkanGpuBuffer> allocate(long quads, boolean onCard) { return (onCard ? card : computer).allocate(quads).orElse(null); }

    void free(Slot<VulkanGpuBuffer> slot) { (onCard(slot) ? card : computer).free(slot); }

    static boolean onCard(Slot<VulkanGpuBuffer> slot) { return !Offload.holds(slot.storage()); }

    /** Whether some terrain is not on the card. */
    boolean offloads() { return computer.usage().live() != 0; }

    /** The page that is given up; its ranges have to move. Null when none is. */
    VulkanGpuBuffer leaving() { return leaving; }

    /** @param excess whether the card holds more than it may: then one more page of it is given up, one after the other */
    void fit(boolean excess) {
        if (!excess && leaving != null) {
            card.stay();
            leaving = null;
        }
        if (!excess || leaving != null) return;
        var page = card.leave().orElse(null);
        if (page != null && !page.isClosed()) leaving = page;
    }

    /** Asked now and then: makes sure of the first page in the computer's memory before the card is full. */
    void prepare() {
        if (!VideoMemory.fits(2 * VideoMemory.PAGE_BYTES)) spare.prepare();
        else if (!offloads() && VideoMemory.fits(4 * VideoMemory.PAGE_BYTES)) spare.close();
    }

    long cardBytes() { return card.usage().capacity() * ResidentTerrainLayout.QUAD_BYTES; }

    void statistics(Map<String, Object> into) {
        var usage = card.usage();
        into.put("pages", usage.pages());
        into.put("capacityBytes", usage.capacity() * ResidentTerrainLayout.QUAD_BYTES);
        into.put("liveBytes", usage.live() * ResidentTerrainLayout.QUAD_BYTES);
        into.put("peakLiveBytes", usage.peakLive() * ResidentTerrainLayout.QUAD_BYTES);
        into.put("offloadedBytes", computer.usage().live() * ResidentTerrainLayout.QUAD_BYTES);
        into.put("peakOffloadedBytes", computer.usage().peakLive() * ResidentTerrainLayout.QUAD_BYTES);
    }

    @Override public void close() {
        card.close();
        computer.close();
        spare.close();
    }
}
