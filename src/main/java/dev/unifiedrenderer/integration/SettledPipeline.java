package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.unifiedrenderer.compiler.SpirvConstants;
import dev.unifiedrenderer.shader.runtime.TracedReflections;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The pipeline of a pack program, and versions of it with the settled uniforms built in.
 *
 * <p>Most uniforms of a pack rarely change: the weather, water over the eyes, effects, the projection, the size of the
 * window. With them as constants the driver drops every branch that cannot run. It also ends the slow state of the GPU,
 * in which the same program takes up to 60 % longer for seconds or minutes.
 *
 * <p>{@link SettledUniforms} decides which version fits the values of a draw. Without one the original draws, and a new
 * version is made on a background thread. Only the fragment shader differs, so all versions cover the same pixels at the
 * same depth. Render thread only, except the making.
 */
final class SettledPipeline {
    /** OFF: originals only. NOW: made at once and on the render thread, so that a test draws nothing else. */
    private enum Mode { OFF, ON, NOW }
    private static final Mode MODE = Mode.valueOf(System.getProperty("unifiedrenderer.settledPipelines", "on").toUpperCase(Locale.ROOT));
    private static final int KEPT = 4;

    private static final AtomicInteger created = new AtomicInteger(), destroyed = new AtomicInteger();

    private record Made(SettledUniforms.Request request, GraphicsPipelines.Graphics graphics) {}

    private final String name;
    private final VkDevice device;
    private final VulkanCommandEncoder encoder;
    private final byte[] fragment;
    private final EarlyPipeline.Creation creation;
    private final EarlyPipeline<GraphicsPipelines.Graphics> original;
    /** Null when only the original draws. */
    private final SettledUniforms<GraphicsPipelines.Graphics> uniforms;
    // Shared with the thread that makes versions.
    private boolean making, failed, doomed;
    private Made made;

    /**
     * Starts to make the original at once, in the background.
     *
     * @param bindings of the program; its uniform block is written each draw
     * @param fragment the fragment shader of the program
     * @param creation makes a pipeline of the program into what it is given; called on other threads
     */
    SettledPipeline(String name, VkDevice device, VulkanCommandEncoder encoder, NativeGraphicsBindings.Plan bindings, byte[] fragment,
                    EarlyPipeline.Creation creation) {
        var block = bindings.requiredUniforms();
        this.name = name;
        this.device = device;
        this.encoder = encoder;
        this.fragment = fragment;
        this.creation = creation;
        boolean now = MODE == Mode.NOW;
        // The driver needs seconds for a program that searches with the ray tracing cores, and a version of it gains next to nothing.
        boolean searches = block.members().stream().anyMatch(member -> member.name().equals(TracedReflections.STRUCTURE));
        uniforms = MODE == Mode.OFF || block.members().isEmpty() || searches ? null
                : new SettledUniforms<>(block.members(), now ? 2 : 120, now ? 0 : 300, KEPT);
        original = EarlyPipeline.graphics(name, device, bindings, (graphics, layout) -> {
            creation.create(graphics, layout);
            PipelineStatistics.log(device, name, graphics.pipeline);
        }).prepare();
    }

    /** Whether the original is there. */
    boolean ready() { return original.settled(); }

    /** Waits until nothing in the background uses what the original is made from. */
    void await() { original.get(); }

    /** The pipeline that draws with the uniform block {@code block}. */
    GraphicsPipelines.Graphics select(byte[] block) {
        var first = original.get();
        if (uniforms == null) return first;
        adopt();
        var version = uniforms.select(block);
        if (idle()) {
            var request = uniforms.request(block);
            if (request != null && start(request)) version = uniforms.select(block);
        }
        return version == null ? first : version;
    }

    private synchronized boolean idle() { return !making && !failed; }

    /** @return whether the version is there already */
    private boolean start(SettledUniforms.Request request) {
        synchronized (this) { making = true; }
        if (MODE == Mode.NOW) {
            make(request);
            adopt();
            return true;
        }
        PipelineMaker.execute(() -> make(request));
        return false;
    }

    private void make(SettledUniforms.Request request) {
        GraphicsPipelines.Graphics graphics = null;
        boolean complete = false;
        try {
            if (!PipelineMaker.stopping() && !doomed()) {
                graphics = original.get().version(SpirvConstants.fold(fragment, request.block(), request.names()));
                creation.create(graphics, 0);
                PipelineStatistics.log(device, name + " settled", graphics.pipeline);
                complete = true;
                created.incrementAndGet();
            }
        } catch (RuntimeException | LinkageError failure) {
            // The original draws the same picture. Another attempt would end the same way.
            synchronized (this) { failed = true; }
            LoggerFactory.getLogger("protium").warn("No version of {} with the settled uniforms built in", name, failure);
        }
        if (!complete && graphics != null) graphics.destroy(device);
        synchronized (this) {
            making = false;
            made = complete ? new Made(request, graphics) : null;
            if (doomed) destroyAll();
        }
    }

    private synchronized boolean doomed() { return doomed; }

    /** Takes over a finished version. */
    private void adopt() {
        Made found;
        synchronized (this) {
            found = made;
            made = null;
        }
        if (found == null) return;
        var displaced = uniforms.add(found.request(), found.graphics());
        if (displaced != null) encoder.queueForDestroy(() -> destroy(displaced));
    }

    private void destroy(GraphicsPipelines.Graphics version) {
        version.destroy(device);
        destroyed.incrementAndGet();
    }

    /** On the game's retirement queue. A version that is being made still needs the original, so its maker finishes this. */
    synchronized void destroy() {
        doomed = true;
        if (!making) destroyAll();
    }

    private void destroyAll() {
        (uniforms == null ? List.<GraphicsPipelines.Graphics>of() : uniforms.versions()).forEach(this::destroy);
        if (made != null) destroy(made.graphics());
        made = null;
        original.destroy();
    }

    static int count() { return created.get(); }
    static String statistics() { return created.get() + " made, " + destroyed.get() + " destroyed"; }
}
