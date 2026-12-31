package dev.unifiedrenderer.game;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import dev.unifiedrenderer.integration.mixin.RenderTypeAccess;
import dev.unifiedrenderer.integration.scene.FeatureRoutes.Route;
import dev.unifiedrenderer.integration.scene.FeatureRoutes.Shape;
import dev.unifiedrenderer.integration.scene.FeatureRoutes.Status;
import dev.unifiedrenderer.integration.scene.FeatureRoutes.Table;
import dev.unifiedrenderer.shader.runtime.FeatureProgram;
import net.minecraft.client.renderer.SkyRenderer.SkyElement;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.pipeline.RenderPipelines.AdditiveVisualEffectParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.BeaconBeamParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.BlockParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.CloudParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.DebugPrimitiveParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.EndPortalParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.EntityParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.ItemParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.LinesParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.ParticleParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.SkyParameters;
import net.minecraft.client.renderer.pipeline.RenderPipelines.TextParameters;
import net.minecraft.client.renderer.pipeline.variant.BlockRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.DebugPrimitiveRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.EntityRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.ItemRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.LineRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.ParticleRenderPipelineVariant;
import net.minecraft.client.renderer.pipeline.variant.TextRenderPipelineVariant;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;

import java.util.Arrays;
import java.util.function.Function;

import static dev.unifiedrenderer.integration.scene.FeatureRoutes.NON_ZERO;
import static dev.unifiedrenderer.integration.scene.FeatureRoutes.ONE_TENTH;
import static dev.unifiedrenderer.integration.scene.FeatureRoutes.OPAQUE;
import static dev.unifiedrenderer.shader.runtime.FeatureProgram.*;

/**
 * What the pack does with each pipeline of Minecraft 26.4. The game makes most of them from a variant when they are first
 * asked for and keeps them. A pack orders what it blends itself, so only those without a stage of the game's own
 * order-independent blending matter here. See {@link Gpu}.
 */
public final class Pipelines {
    /** Those that are drawn in a way of their own somewhere. */
    public static final RenderPipeline CRUMBLING = RenderPipelines.crumbling(null), LIGHTNING = effect(PrimitiveTopology.QUADS), DRAGON_RAYS = effect(PrimitiveTopology.TRIANGLES),
            EYES = entity(EntityRenderPipelineVariant.EYES), ENTITY_CUTOUT = entity(EntityRenderPipelineVariant.CUTOUT), ENTITY_CUTOUT_CULL = entity(EntityRenderPipelineVariant.CUTOUT_CULL),
            ENTITY_CUTOUT_DISSOLVE = entity(EntityRenderPipelineVariant.CUTOUT_DISSOLVE), ENTITY_TRANSLUCENT = entity(EntityRenderPipelineVariant.TRANSLUCENT),
            ITEM_CUTOUT = item(ItemRenderPipelineVariant.CUTOUT), ITEM_TRANSLUCENT = item(ItemRenderPipelineVariant.TRANSLUCENT),
            BEACON_BEAM_OPAQUE = beam(false), BEACON_BEAM_TRANSLUCENT = beam(true), END_CRYSTAL_BEAM = entity(EntityRenderPipelineVariant.END_CRYSTAL_BEAM),
            TEXT_POLYGON_OFFSET = text(TextRenderPipelineVariant.WORLD_POLYGON_OFFSET), TEXT = text(TextRenderPipelineVariant.WORLD), TEXT_SEE_THROUGH = text(TextRenderPipelineVariant.WORLD_SEE_THROUGH),
            ENTITY_SOLID = entity(EntityRenderPipelineVariant.SOLID), ENTITY_TRANSLUCENT_EMISSIVE = entity(EntityRenderPipelineVariant.TRANSLUCENT_EMISSIVE), BANNER_PATTERN = entity(EntityRenderPipelineVariant.BANNER_PATTERN),
            ENERGY_SWIRL = entity(EntityRenderPipelineVariant.ENERGY_SWIRL), ARMOR_CUTOUT_NO_CULL = entity(EntityRenderPipelineVariant.ARMOR_CUTOUT_NO_CULL),
            ARMOR_CUTOUT_NO_CULL_GLINT = entity(EntityRenderPipelineVariant.ARMOR_CUTOUT_NO_CULL_GLINT), ITEM_CUTOUT_GLINT = item(ItemRenderPipelineVariant.CUTOUT_GLINT),
            LINES = lines(LineRenderPipelineVariant.SOLID), LINES_TRANSLUCENT = lines(LineRenderPipelineVariant.TRANSLUCENT), END_PORTAL = portal(false);

    private Pipelines() {}

    /** How the draws of a render type are made. */
    public static RenderPipeline of(PreparedRenderType type) { return type.pipelineProvider().apply(null); }
    public static RenderPipeline of(RenderType type) { return ((RenderTypeAccess) type).unifiedRenderer$pipeline(); }

    private static RenderPipeline entity(EntityRenderPipelineVariant variant) { return RenderPipelines.entity(new EntityParameters(variant, null)); }
    private static RenderPipeline item(ItemRenderPipelineVariant variant) { return RenderPipelines.item(new ItemParameters(variant, null)); }
    private static RenderPipeline text(TextRenderPipelineVariant variant) { return RenderPipelines.text(new TextParameters(variant, null)); }
    private static RenderPipeline effect(PrimitiveTopology topology) { return RenderPipelines.additiveVisualEffect(new AdditiveVisualEffectParameters(topology, null)); }
    private static RenderPipeline beam(boolean translucent) { return RenderPipelines.beaconBeam(new BeaconBeamParameters(translucent, null)); }

    @SafeVarargs private static <V> RenderPipeline[] each(Function<V, RenderPipeline> made, V... variants) {
        return Arrays.stream(variants).map(made).toArray(RenderPipeline[]::new);
    }

    /** What this version draws where 26.3 uses the pipeline of this name, or null where it draws nothing of the kind. For the tests. */
    public static String drawnFor(String name) { return name.equals("secondary_block_outline") ? "lines" : name; }

    /** Whether the mask that keeps water out of a boat is a picture of its own, which only the water reads, or part of the scene's depth. */
    public static final boolean WATER_MASK_APART = true;
    /** Whether a draw that writes no color leaves every picture of the pack alone, or only the first one. */
    public static final boolean COLORLESS_EVERYWHERE = true;
    /** How far the wall of the world border is pulled towards the camera, as slope factor and constant. */
    public static final float BORDER_DEPTH_BIAS = 0f;
    /** Whether this pipeline draws into that picture. */
    public static boolean masksWater(RenderPipeline pipeline) { return pipeline == RenderPipelines.WATER_MASK; }

    /** The mask that keeps water out of a boat only writes its depth here, where the game writes it as a color. */
    public static boolean writesColor(RenderPipeline pipeline) { return pipeline != RenderPipelines.WATER_MASK && Gpu.targets(pipeline).getFirst().writeMask() != 0; }

    public static void routes(Table table) {
        table.models(Status.NATIVE, ENTITIES, BLOCK, HAND, ONE_TENTH, ENTITY_CUTOUT, ENTITY_CUTOUT_CULL, ITEM_CUTOUT, ARMOR_CUTOUT_NO_CULL,
                entity(EntityRenderPipelineVariant.ARMOR_DECAL_CUTOUT_NO_CULL), entity(EntityRenderPipelineVariant.WOLF_ARMOR_CRACKS), ENTITY_CUTOUT_DISSOLVE);
        table.models(Status.NATIVE, ENTITIES, BLOCK, HAND, OPAQUE, ENTITY_SOLID);
        // Iris maps these to the entity program whoever submits them.
        table.models(Status.NATIVE, ENTITIES, ENTITIES, ENTITIES, ONE_TENTH, END_CRYSTAL_BEAM, ENERGY_SWIRL);
        table.models(Status.NATIVE, ENTITIES_TRANSLUCENT, BLOCK_TRANSLUCENT, HAND, ONE_TENTH, ENTITY_TRANSLUCENT, entity(EntityRenderPipelineVariant.TRANSLUCENT_CULL),
                ITEM_TRANSLUCENT, BANNER_PATTERN, entity(EntityRenderPipelineVariant.BREEZE_WIND));
        table.models(Status.NATIVE, ENTITIES_GLINT, ENTITIES_GLINT, HAND_GLINT, ONE_TENTH, ARMOR_CUTOUT_NO_CULL_GLINT,
                entity(EntityRenderPipelineVariant.SOLID_GLINT), ITEM_CUTOUT_GLINT);
        table.models(Status.NATIVE, ENTITIES_TRANSLUCENT_GLINT, ENTITIES_TRANSLUCENT_GLINT, HAND_GLINT, ONE_TENTH, item(ItemRenderPipelineVariant.TRANSLUCENT_GLINT));
        table.models(Status.FALLBACK, ENTITIES_GLINT, ENTITIES_GLINT, HAND_GLINT, ONE_TENTH, item(ItemRenderPipelineVariant.CUTOUT_GLINT_SPECIAL));
        table.models(Status.FALLBACK, ENTITIES_TRANSLUCENT_GLINT, ENTITIES_TRANSLUCENT_GLINT, HAND_GLINT, ONE_TENTH, item(ItemRenderPipelineVariant.TRANSLUCENT_GLINT_SPECIAL));
        table.models(Status.NATIVE, FeatureProgram.EYES, FeatureProgram.EYES, FeatureProgram.EYES, NON_ZERO, EYES, ENTITY_TRANSLUCENT_EMISSIVE);

        table.single(Shape.BLOCK, TERRAIN, OPAQUE, true, block(BlockRenderPipelineVariant.SOLID));
        table.single(Shape.BLOCK, TERRAIN, 0.5f, true, block(BlockRenderPipelineVariant.CUTOUT));
        table.single(Shape.BLOCK, BLOCK, ONE_TENTH, true, block(BlockRenderPipelineVariant.TRANSLUCENT));
        table.single(Shape.PLAIN, BEACON, NON_ZERO, true, BEACON_BEAM_OPAQUE, BEACON_BEAM_TRANSLUCENT);
        table.single(Shape.PLAIN, FeatureProgram.LIGHTNING, NON_ZERO, true, LIGHTNING);
        table.single(Shape.TRIANGLES, FeatureProgram.LIGHTNING, NON_ZERO, true, DRAGON_RAYS);
        table.single(Shape.PLAIN, DAMAGE, 0.004f, false, CRUMBLING);
        table.single(Shape.PLAIN, BASIC, NON_ZERO, false, RenderPipelines.WATER_MASK);

        table.single(Shape.LINE, LINE, OPAQUE, false, LINES, LINES_TRANSLUCENT);
        table.add(lines(LineRenderPipelineVariant.SOLID_WITH_DEPTH_BIAS), new Route(Status.FALLBACK, Shape.LINE, LINE, LINE, LINE, OPAQUE, false));
        table.single(Shape.LEASH, BASIC, OPAQUE, true, RenderPipelines.LEASH);
        // Iris replaces the portal effect by a moving texture on an entity_solid cube.
        table.single(Shape.PORTAL, BLOCK, ONE_TENTH, true, END_PORTAL, portal(true));

        table.text(Status.NATIVE, TEXT_POLYGON_OFFSET, TEXT, TEXT_SEE_THROUGH,
                text(TextRenderPipelineVariant.WORLD_GRAYSCALE), text(TextRenderPipelineVariant.WORLD_GRAYSCALE_SEE_THROUGH));
        table.text(Status.FALLBACK, text(TextRenderPipelineVariant.WORLD_GRAYSCALE_POLYGON_OFFSET));

        table.none(Status.NATIVE, each(element -> RenderPipelines.sky(new SkyParameters(element)), SkyElement.values()));
        table.none(Status.NATIVE, each(variant -> RenderPipelines.particle(new ParticleParameters(variant, null)),
                ParticleRenderPipelineVariant.OPAQUE, ParticleRenderPipelineVariant.TRANSLUCENT, ParticleRenderPipelineVariant.WEATHER));
        table.none(Status.NATIVE, RenderPipelines.worldBorder(null));
        table.none(Status.FALLBACK, RenderPipelines.GLINT);
        table.none(Status.VANILLA_OVERLAY, RenderPipelines.ANIMATE_SPRITE_BLIT, RenderPipelines.ANIMATE_SPRITE_INTERPOLATE, RenderPipelines.LIGHTMAP, RenderPipelines.TRACY_BLIT,
                RenderPipelines.SCREEN_EFFECT, RenderPipelines.PANORAMA, RenderPipelines.ENTITY_OUTLINE_BLIT, RenderPipelines.OUTLINE_CULL, RenderPipelines.OUTLINE_NO_CULL,
                lines(LineRenderPipelineVariant.TRANSLUCENT_NO_DEPTH_WRITE));
        table.none(Status.VANILLA_OVERLAY, each(variant -> RenderPipelines.debugPrimitive(new DebugPrimitiveParameters(variant, null)),
                DebugPrimitiveRenderPipelineVariant.POINTS, DebugPrimitiveRenderPipelineVariant.QUADS, DebugPrimitiveRenderPipelineVariant.TRIANGLE_FAN));
        table.none(Status.SUPPRESSED, RenderPipelines.entityShadow(null), RenderPipelines.clouds(new CloudParameters(false)), RenderPipelines.clouds(new CloudParameters(true)));
        table.none(Status.UNSUPPORTED, RenderPipelines.BLIT_DEPTH_BOUNDS, RenderPipelines.OIT_DEPTH_BOUNDS_CULL, RenderPipelines.BLIT_SKY, RenderPipelines.OIT_COMPOSITE, RenderPipelines.INTEGRATE_DEPTH);
    }

    private static RenderPipeline block(BlockRenderPipelineVariant variant) { return RenderPipelines.block(new BlockParameters(variant, null)); }
    private static RenderPipeline lines(LineRenderPipelineVariant variant) { return RenderPipelines.lines(new LinesParameters(variant, null)); }
    private static RenderPipeline portal(boolean gateway) { return RenderPipelines.endPortal(new EndPortalParameters(gateway, false)); }
}
