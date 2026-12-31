package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import org.slf4j.LoggerFactory;

import java.util.concurrent.CompletableFuture;

/**
 * One page in the computer's memory, made before it is needed: Windows takes up to 100 ms to hand out one, which would be a
 * visible stop on the render thread.
 */
final class SparePage implements AutoCloseable {
    private final String name;
    private final int usage;
    private final long bytes;
    private final boolean drawn;
    private CompletableFuture<VulkanGpuBuffer> coming;

    /** @param drawn whether the picture needs the page: {@link Offload#fits} */
    SparePage(String name, int usage, long bytes, boolean drawn) {
        this.drawn = drawn;
        this.name = name;
        this.usage = usage | Offload.USAGE;
        this.bytes = bytes;
    }

    boolean is(int usage, long bytes) { return this.usage == (usage | Offload.USAGE) && this.bytes == bytes; }

    /** Starts to make the page unless it is there, on its way, or without room. */
    void prepare() {
        if (coming != null || !Offload.fits(bytes, drawn)) return;
        var device = RendererDiagnostics.borrowedVulkanDevice();
        var page = coming = new CompletableFuture<>();
        Thread.ofPlatform().daemon().name("Protium memory").priority(Thread.MIN_PRIORITY).start(() -> {
            try {
                page.complete(HostPage.possible(device) ? HostPage.create(device, usage, bytes) : new VulkanGpuBuffer.Direct(device, () -> name, usage, bytes, false));
            } catch (Throwable cause) {
                LoggerFactory.getLogger("protium").warn("No page of {} MB in the computer's memory", bytes >> 20, cause);
                page.complete(null);
            }
        });
    }

    boolean ready() { return coming != null && coming.isDone(); }

    /** The page now, even if that means to wait for it. Null when the computer has no room. */
    VulkanGpuBuffer take() {
        prepare();
        if (coming == null) return null;
        var page = coming.join();
        coming = null;
        return page;
    }

    @Override public void close() {
        if (coming == null) return;
        var page = coming.join();
        coming = null;
        if (page != null) page.close();
    }
}
