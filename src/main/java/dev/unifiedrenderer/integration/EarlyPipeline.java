package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.profiling.FrameTimeline;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.lwjgl.vulkan.VK10.vkDestroyDescriptorSetLayout;

/**
 * A pipeline that is made in the background before anything draws with it. Otherwise its first draw stops the game until the
 * driver has compiled its shaders. A draw that comes first makes the pipeline itself, or waits for the one that is being made.
 *
 * <p>Render thread only, except the making.
 */
final class EarlyPipeline<T> {
    interface Creation { void create(GraphicsPipelines.Graphics graphics, long descriptorLayout); }

    private static final AtomicInteger early = new AtomicInteger(), late = new AtomicInteger();

    private final String name;
    private final Supplier<T> creation;
    private final Consumer<T> destruction;
    private final Object creating = new Object();
    private volatile T made;
    private volatile boolean tried;
    private boolean requested;
    // Shared with the thread that makes it.
    private boolean making, doomed;

    EarlyPipeline(String name, Supplier<T> creation, Consumer<T> destruction) {
        this.name = name;
        this.creation = creation;
        this.destruction = destruction;
    }

    /** A graphics pipeline for descriptor sets of {@code bindings} with dynamic uniforms. */
    static EarlyPipeline<GraphicsPipelines.Graphics> graphics(String name, VkDevice device, NativeGraphicsBindings.Plan bindings, Creation creation) {
        return new EarlyPipeline<>(name, () -> {
            var graphics = new GraphicsPipelines.Graphics();
            long layout = NativeGraphicsDescriptors.layoutWithDynamicUniforms(device, bindings);
            boolean complete = false;
            try {
                creation.create(graphics, layout);
                complete = true;
            } finally {
                // The pipeline fits every set whose layout is made the same way, and does not need this one again.
                vkDestroyDescriptorSetLayout(device, layout, null);
                if (!complete) graphics.destroy(device);
            }
            return graphics;
        }, graphics -> graphics.destroy(device));
    }

    /** Starts to make it, once. */
    EarlyPipeline<T> prepare() {
        if (made != null || requested) return this;
        requested = true;
        PipelineMaker.execute(this::makeEarly);
        return this;
    }

    private void makeEarly() {
        synchronized (this) {
            if (doomed || PipelineMaker.stopping()) return;
            making = true;
        }
        try {
            if (make()) early.incrementAndGet();
        } catch (RuntimeException | LinkageError failure) {
            // The first draw tries again and reports it.
            LoggerFactory.getLogger("protium").warn("No early pipeline for {}", name, failure);
        } finally {
            tried = true;
            synchronized (this) {
                making = false;
                if (doomed) destroyMade();
            }
        }
    }

    /** Whether a draw would not have to wait, or would have to make it itself because that failed before. */
    boolean settled() { return tried || made != null; }

    T get() {
        if (made == null) {
            long start = System.nanoTime();
            if (make()) late.incrementAndGet();
            FrameTimeline.add(FrameTimeline.row(), "cpu waiting for pipelines", (System.nanoTime() - start) / 1e6);
        }
        return made;
    }

    /** @return false when another thread was first */
    private boolean make() {
        synchronized (creating) {
            if (made != null) return false;
            made = creation.get();
            return true;
        }
    }

    /** On the game's retirement queue. A thread that is making it finishes this. */
    synchronized void destroy() {
        doomed = true;
        if (!making) destroyMade();
    }

    private void destroyMade() {
        if (made != null) destruction.accept(made);
        made = null;
    }

    static int count() { return early.get() + late.get(); }
    static String statistics() { return early.get() + " made early, " + late.get() + " by the first draw"; }
}
