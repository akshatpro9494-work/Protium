package dev.unifiedrenderer.integration.scene;

import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.unifiedrenderer.game.Pipelines;
import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs.Kind;
import dev.unifiedrenderer.shader.runtime.FeatureProgram;

import java.util.EnumSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

import static dev.unifiedrenderer.shader.runtime.FeatureProgram.*;

/**
 * What happens to every vanilla pipeline when the pack draws the world. The pipeline and the submission's owner select
 * the pack program, as in Iris; everything else about a draw comes from the vanilla pipeline ({@link FeatureState}).
 */
public final class FeatureRoutes {
    public enum Status {
        /** Drawn by the pack as Iris draws it. */
        NATIVE,
        /** Drawn with the closest pack program, because Iris has no exact one either or the case is rare. */
        FALLBACK,
        /** Drawn by the game over the finished image. */
        VANILLA_OVERLAY,
        /** Left out on purpose: Iris or the pack replaces it. */
        SUPPRESSED,
        UNSUPPORTED
    }

    /** How the submitted vertices are read. */
    public enum Shape {
        /** The entity format with light, overlay and normal. */
        MODEL,
        /** Chunk format blocks outside a chunk, such as falling and pushed blocks. */
        BLOCK,
        /** Position, texture and color only; what is missing takes Iris's defaults. */
        PLAIN,
        /** The same with three corners to a face. */
        TRIANGLES,
        /** Glyphs: light and a face normal. */
        TEXT,
        /** Two ends with a direction, which the pack widens. */
        LINE,
        /** Colored and lit faces without a texture, such as the plate behind a name. */
        PLATE,
        /** A strip of colored and lit vertices. */
        LEASH,
        /** Bare faces that Iris draws with the portal texture. */
        PORTAL,
        /** Never part of a model submission: terrain, sky, particles, weather, GUI and blits. */
        NONE;

        public PrimitiveTopology topology() {
            return switch (this) {
                case LINE -> PrimitiveTopology.LINES;
                case LEASH -> PrimitiveTopology.TRIANGLE_STRIP;
                case TRIANGLES -> PrimitiveTopology.TRIANGLES;
                default -> PrimitiveTopology.QUADS;
            };
        }
        /** The game's sampler that the pack reads as the diffuse texture. */
        public String diffuse() { return this == PORTAL ? "Sampler1" : "Sampler0"; }
    }

    /** The alpha test is off. */
    public static final float OPAQUE = -1;
    public static final float ONE_TENTH = 0.1f, NON_ZERO = 0.0001f;

    /** One pipeline drawn with one program. */
    public record Draw(Route route, FeatureProgram program, float alpha) {
        public Shape shape() { return route.shape; }
        /** The hand's second pass draws the whole hand with the translucent programs. */
        public FeatureProgram program(boolean translucentHand) { return translucentHand ? program.translucentHand() : program; }
    }

    /** @param casts whether Iris's shadow pass draws it */
    public record Route(Status status, Shape shape, FeatureProgram entity, FeatureProgram block, FeatureProgram hand,
                        float alpha, boolean casts) {
        public boolean drawn() { return shape != Shape.NONE && (status == Status.NATIVE || status == Status.FALLBACK); }

        private Draw draw(Kind owner) {
            var program = owner == Kind.HAND ? hand : owner == Kind.BLOCK_ENTITY ? block : entity;
            // Only an entity's own solid models skip the test; Iris has one tested program for the other owners.
            float test = alpha == OPAQUE && program != entity ? ONE_TENTH
                    : shape == Shape.TEXT && program == HAND ? NON_ZERO : alpha;
            return new Draw(this, program, test);
        }
    }

    private static final Map<RenderPipeline, Route> ROUTES = new IdentityHashMap<>();
    private static final Map<RenderPipeline, Map<Kind, Draw>> DRAWS = new IdentityHashMap<>();

    static {
        Pipelines.routes(new Table());
        ROUTES.forEach((pipeline, route) -> {
            if (!route.drawn()) return;
            var draws = new java.util.EnumMap<Kind, Draw>(Kind.class);
            for (var kind : Kind.values()) draws.put(kind, route.draw(kind));
            DRAWS.put(pipeline, draws);
        });
    }

    private FeatureRoutes() {}

    /** Takes the routes of the game's pipelines: {@link Pipelines}. */
    public static final class Table {
        private Table() {}

        public void add(RenderPipeline pipeline, Route route) {
            if (ROUTES.put(pipeline, route) != null) throw new IllegalStateException("Two routes for " + pipeline.getLocation());
        }

        /** Models, whose program depends on who submits them. */
        public void models(Status status, FeatureProgram entity, FeatureProgram block, FeatureProgram hand, float alpha, RenderPipeline... pipelines) {
            for (var pipeline : pipelines) add(pipeline, new Route(status, Shape.MODEL, entity, block, hand, alpha, true));
        }

        /** Drawn with one program whoever submits them. */
        public void single(Shape shape, FeatureProgram program, float alpha, boolean casts, RenderPipeline... pipelines) {
            for (var pipeline : pipelines) add(pipeline, new Route(Status.NATIVE, shape, program, program, program, alpha, casts));
        }

        public void text(Status status, RenderPipeline... pipelines) {
            for (var pipeline : pipelines) add(pipeline, new Route(status, Shape.TEXT, ENTITIES_TRANSLUCENT, BLOCK_TRANSLUCENT, HAND, ONE_TENTH, false));
        }

        public void none(Status status, RenderPipeline... pipelines) {
            for (var pipeline : pipelines) add(pipeline, new Route(status, Shape.NONE, null, null, null, OPAQUE, false));
        }
    }

    /** Null for a pipeline that is not vanilla's. */
    public static Route route(RenderPipeline pipeline) { return ROUTES.get(pipeline); }

    /** How to draw a submission, or null when the pack does not draw it here. */
    public static Draw resolve(RenderPipeline pipeline, Kind owner, boolean shadow) {
        var draws = DRAWS.get(pipeline);
        if (draws == null) return null;
        var draw = draws.get(owner);
        // The shadow pass has one program; it needs the shape and not the scene program.
        if (shadow) return draw.route.casts && Programs.ENABLED.contains(ENTITIES) ? draw : null;
        return Programs.ENABLED.contains(draw.program) ? draw : null;
    }

    /** Every pipeline that the pack can draw, with each program it can draw with. */
    public static void forEach(java.util.function.BiConsumer<RenderPipeline, FeatureProgram> action) {
        DRAWS.forEach((pipeline, draws) -> {
            var programs = EnumSet.noneOf(FeatureProgram.class);
            for (var draw : draws.values()) {
                programs.add(draw.program(false));
                programs.add(draw.program(true));
            }
            programs.forEach(program -> action.accept(pipeline, program));
        });
    }

    /** The programs this run compiles. */
    public static Set<FeatureProgram> enabled() { return Programs.ENABLED; }

    /** Apart, so that the table can be read without a render mode. */
    private static final class Programs {
        static final Set<FeatureProgram> ENABLED = EnumSet.noneOf(FeatureProgram.class);
        static {
            if (RenderMode.feature("unifiedrenderer.persistentOverworldOpaqueBlocks")) {
                ENABLED.add(BLOCK);
                if (RenderMode.feature("unifiedrenderer.persistentOverworldOpaqueEntities")) ENABLED.add(ENTITIES);
                if (RenderMode.feature("unifiedrenderer.persistentOverworldArmorGlint")) ENABLED.addAll(Set.of(ENTITIES_GLINT, ARMOR_GLINT));
                if (RenderMode.feature("unifiedrenderer.persistentOverworldSpecialFeatures"))
                    ENABLED.addAll(Set.of(BEACON, FeatureProgram.EYES, FeatureProgram.LIGHTNING, DAMAGE));
                if (GameFeatureInputs.TRANSLUCENT_ENTITIES) ENABLED.add(ENTITIES_TRANSLUCENT);
                if (GameFeatureInputs.WORLD_TEXT) ENABLED.addAll(Set.of(BLOCK_TRANSLUCENT, BASIC, LINE, TERRAIN, ENTITIES_TRANSLUCENT_GLINT));
                if (RenderMode.feature("unifiedrenderer.persistentOverworldHand")) {
                    ENABLED.addAll(Set.of(HAND, HAND_GLINT));
                    if (Boolean.parseBoolean(System.getProperty("unifiedrenderer.persistentOverworldHandWater", "true")))
                        ENABLED.addAll(Set.of(HAND_WATER, HAND_WATER_GLINT));
                }
            }
            // Not every version of the game has a use for each.
            var used = EnumSet.noneOf(FeatureProgram.class);
            FeatureRoutes.forEach((pipeline, program) -> used.add(program));
            ENABLED.retainAll(used);
        }
    }
}
