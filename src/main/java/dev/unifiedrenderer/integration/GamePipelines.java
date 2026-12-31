package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;

import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Supplier;

/**
 * The game compiles its pipelines on other threads while it loads. Whoever leaves in that time makes it destroy the device under
 * them, which leaks what they made and can crash the process. Here the device waits for them, and what nobody took over is freed.
 */
public final class GamePipelines {
    private static final Set<VulkanRenderPipeline> made = ConcurrentHashMap.newKeySet();
    private static final ReentrantReadWriteLock device = new ReentrantReadWriteLock();
    private static boolean closed;

    private GamePipelines() {}

    public static VulkanRenderPipeline make(Supplier<VulkanRenderPipeline> compiler) {
        if (RenderMode.CURRENT != RenderMode.PLAY) return compiler.get();
        device.readLock().lock();
        try {
            if (closed) throw new CancellationException("The game is closing");
            var pipeline = compiler.get();
            made.add(pipeline);
            return pipeline;
        } finally {
            device.readLock().unlock();
        }
    }

    public static void destroyed(VulkanRenderPipeline pipeline) { made.remove(pipeline); }

    /** Returns once no thread compiles any more; later requests are refused. */
    public static void deviceCloses() {
        device.writeLock().lock();
        closed = true;
        device.writeLock().unlock();
    }

    /** After the last frame has finished and the game has destroyed its own. */
    public static void destroyRest() { for (var pipeline : made) pipeline.destroy(); }
}
