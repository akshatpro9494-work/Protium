package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.game.Pipelines;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** Which routes were drawn and which submissions could not be. Render thread only. */
public final class RouteCounters {
    private static final Logger LOGGER = LoggerFactory.getLogger("Protium routes");
    private static final Map<RenderPipeline, long[]> drawn = new IdentityHashMap<>();
    private static final Map<String, Long> skipped = new TreeMap<>();

    private RouteCounters() {}

    public static void drawn(RenderPipeline pipeline) { drawn(pipeline, 1); }
    public static void drawn(RenderPipeline pipeline, int submissions) { drawn.computeIfAbsent(pipeline, unused -> new long[1])[0] += submissions; }

    /** A submission that should have been drawn. It costs one log line for each pipeline and reason, not one per frame. */
    public static void skipped(RenderPipeline pipeline, String reason) { skipped(name(pipeline), reason); }
    public static void skipped(String what, String reason) {
        String key = what + ": " + reason;
        if (skipped.merge(key, 1L, Long::sum) == 1) LOGGER.warn("Not drawn: {}", key);
    }

    public static void clear() {
        drawn.clear();
        skipped.clear();
    }

    /** Draws by pipeline name. */
    public static Map<String, Long> drawn() {
        var result = new TreeMap<String, Long>();
        drawn.forEach((pipeline, count) -> result.put(name(pipeline), count[0]));
        return result;
    }

    /** The vanilla constant in lower case; vanilla gives some pipelines the location of another one. */
    static String name(RenderPipeline pipeline) {
        return Names.BY_PIPELINE.getOrDefault(pipeline, pipeline.getLocation().toString());
    }

    /** Read when the first name is needed. */
    private static final class Names {
        static final Map<RenderPipeline, String> BY_PIPELINE = new IdentityHashMap<>();
        static {
            for (var owner : new Class<?>[]{Pipelines.class, RenderPipelines.class}) for (var field : owner.getFields()) {
                try {
                    if (field.getType() == RenderPipeline.class) BY_PIPELINE.put((RenderPipeline) field.get(null), field.getName().toLowerCase(Locale.ROOT));
                } catch (IllegalAccessException impossible) {
                    throw new AssertionError(impossible);
                }
            }
        }
    }

    public static Map<String, Long> skipped() { return new TreeMap<>(skipped); }

    /** Draws by what the route table says about them. */
    public static Map<FeatureRoutes.Status, Long> statuses() {
        var result = new java.util.EnumMap<FeatureRoutes.Status, Long>(FeatureRoutes.Status.class);
        drawn.forEach((pipeline, count) -> result.merge(FeatureRoutes.route(pipeline).status(), count[0], Long::sum));
        long missing = skipped.values().stream().mapToLong(Long::longValue).sum();
        if (missing != 0) result.put(FeatureRoutes.Status.UNSUPPORTED, missing);
        return result;
    }
}
