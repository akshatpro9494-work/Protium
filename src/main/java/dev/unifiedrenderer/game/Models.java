package dev.unifiedrenderer.game;

import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.util.ARGB;
import java.util.function.Consumer;
import com.mojang.blaze3d.vertex.QuadInstance;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.core.BlockPos;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.FluidRenderer;
import com.mojang.blaze3d.platform.Transparency;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.math.Axis;
import com.mojang.blaze3d.vertex.VertexFormat;
import net.minecraft.client.renderer.SpriteCoordinateExpander;
import net.minecraft.client.renderer.SubmitNodeCollection;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import net.minecraft.client.renderer.SubmitNodeStorage;
import net.minecraft.client.renderer.feature.phase.FeatureRenderPhase;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.sprite.Material;
import net.minecraft.core.Direction;
import net.minecraft.world.item.equipment.trim.TrimMaterial;

/** What the game's models and their submissions are made of, where its versions keep it differently. See {@link Gpu}. */
public final class Models {
    /** The formats of an entity's vertices: position, color, texture, overlay, light and normal, and what a glint adds. */
    public static final List<VertexFormat> ENTITY = List.of(DefaultVertexFormat.ENTITY, DefaultVertexFormat.ENTITY_GLINT_SPECIAL);

    private Models() {}

    /** Whether vertices of this format are those of an entity: position, color, texture, overlay, light and normal. */
    public static boolean entity(VertexFormat format) { return format.equals(DefaultVertexFormat.ENTITY) || format.equals(DefaultVertexFormat.ENTITY_GLINT_SPECIAL); }

    /** The side whose shade a face takes instead of its own, or null. */
    public static Direction shading(BakedQuad.MaterialInfo material) { return material.shadeDirectionOverride(); }

    public static BakedQuad.MaterialInfo material(Material.Baked sprite, Transparency looks, int tint, Direction shading, int emission) {
        return BakedQuad.MaterialInfo.of(sprite, looks, tint, shading, emission);
    }

    /** What a buffer that moves texture coordinates into an atlas writes to, and where in the atlas. */
    public static VertexConsumer behind(SpriteCoordinateExpander buffer) { return buffer.delegate(); }
    public static UvMapping place(SpriteCoordinateExpander buffer) { return buffer.mapping(); }

    /** The name of the colors of an armor trim. */
    public static String trimColors(TrimMaterial material) { return material.paletteId().getPath(); }

    /** Debug shapes that the world hides, and those over everything. */
    public static FeatureRenderPhase<?> shapes(SubmitNodeCollection submits, boolean onTop) { return onTop ? submits.alwaysOnTopGizmos : submits.translucentGizmos; }

    /** Names that show through walls. */
    public static FeatureRenderPhase<?>[] seeThrough(SubmitNodeStorage submits) { return new FeatureRenderPhase<?>[]{submits.seeThrough()}; }

    /** Whether an entity can be seen from {@code eye}, and is near enough to be drawn. */
    public static boolean shown(EntityRenderDispatcher entities, Entity entity, Frustum view, Vec3 eye, float partial) {
        return entities.shouldRender(entity, view, eye.x, eye.y, eye.z, partial);
    }

    /** For reports. */
    public static String name(PreparedRenderType type) { return type.name(); }

    public static void turn(PoseStack pose, Axis axis, float degrees) { pose.rotateDegrees(axis, degrees); }

    /** Draws a fluid as the game does. @param layer is told where the faces that follow go */
    public static void fluid(FluidRenderer renderer, BlockAndTintGetter world, BlockPos position, Consumer<ChunkSectionLayer> layer, FluidRenderer.Output output, BlockState block, FluidState fluid) {
        renderer.tesselate(world, position, (chosen, x, y, z, face, color, shade, light) -> {
            layer.accept(chosen);
            int shaded = ARGB.scaleRGB(color, shade);
            for (int i = 0; i < 4; i++) {
                var corner = face.position(i);
                long texture = face.packedUV(i);
                SceneTerrainInputs.fluidVertex(x + corner.x(), y + corner.y(), z + corner.z(), shaded, UVPair.unpackU(texture), UVPair.unpackV(texture), light);
            }
            output.put(chosen, x, y, z, face, color, shade, light);
        }, block, fluid);
    }

    /** The color of a corner of a block face as it is written to a mesh. */
    public static int color(QuadInstance face, int corner) { return ARGB.scaleRGB(face.getColor(), face.getBrightness(corner)); }
}
