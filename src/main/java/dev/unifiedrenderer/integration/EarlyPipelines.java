package dev.unifiedrenderer.integration;

import org.lwjgl.vulkan.VkDevice;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * An {@link EarlyPipeline} for each kind of draw. Render thread only, except the making.
 *
 * @param <K> says which pipeline
 */
final class EarlyPipelines<K> {
    interface Creation<K> { void create(K key, GraphicsPipelines.Graphics graphics, long descriptorLayout); }

    private final VkDevice device;
    private final Function<K, NativeGraphicsBindings.Plan> bindings;
    private final Creation<K> creation;
    private final Map<K, EarlyPipeline<GraphicsPipelines.Graphics>> pipelines = new HashMap<>();

    EarlyPipelines(VkDevice device, Function<K, NativeGraphicsBindings.Plan> bindings, Creation<K> creation) {
        this.device = device;
        this.bindings = bindings;
        this.creation = creation;
    }

    void prepare(Collection<K> keys) { keys.forEach(key -> of(key).prepare()); }

    /** Whether no draw that was asked for or prepared would wait. */
    boolean settled() { return pipelines.values().stream().allMatch(EarlyPipeline::settled); }

    GraphicsPipelines.Graphics get(K key) { return of(key).get(); }

    private EarlyPipeline<GraphicsPipelines.Graphics> of(K key) {
        return pipelines.computeIfAbsent(key, made -> EarlyPipeline.graphics(made.toString(), device, bindings.apply(made),
                (graphics, layout) -> creation.create(made, graphics, layout)));
    }

    /** On the game's retirement queue. */
    void destroy() { pipelines.values().forEach(EarlyPipeline::destroy); }
}
