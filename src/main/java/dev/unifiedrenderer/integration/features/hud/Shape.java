package dev.unifiedrenderer.integration.features.hud;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2f;
import org.joml.Matrix3x2fc;

/**
 * Something of the interface made of free quads, in one color or from a texture.
 *
 * @param corners x and y of four corners for each quad, against the clock
 * @param texture where each corner lies in the texture, or null
 */
public record Shape(Matrix3x2fc pose, float[] corners, float[] texture, int color, TextureSetup textureSetup, ScreenRectangle bounds) implements GuiElementRenderState {
    /** @param half half the side of a square around the origin that holds everything */
    public static Shape of(Matrix3x2fc pose, float[] corners, float[] texture, int color, TextureSetup setup, int half) {
        var fixed = new Matrix3x2f(pose);
        return new Shape(fixed, corners, texture, color, setup, new ScreenRectangle(-half, -half, 2 * half, 2 * half).transformMaxBounds(fixed));
    }

    @Override public void buildVertices(VertexConsumer vertices) {
        for (int i = 0; i < corners.length; i += 2) {
            var vertex = vertices.addVertexWith2DPose(pose, corners[i], corners[i + 1]);
            if (texture != null) vertex.setUv(texture[i], texture[i + 1]);
            vertex.setColor(color);
        }
    }

    @Override public net.minecraft.client.gui.GuiPipeline pipeline() { return texture == null ? net.minecraft.client.gui.GuiPipeline.DEFAULT : net.minecraft.client.gui.GuiPipeline.TEXTURED; }
    @Override public ScreenRectangle scissorArea() { return null; }

    /** A square around the origin whose corners are round by this much; with half its side it is a circle. Against the clock, x and y of each point. */
    private static float[] outline(float half, float corner) {
        int steps = corner == 0 ? 1 : 16;
        var points = new float[steps * 8];
        for (int side = 0; side < 4; side++) for (int i = 0; i < steps; i++) {
            double angle = -Math.PI / 2 * (side + (steps == 1 ? .5 : (double) i / (steps - 1)));
            int right = side == 0 || side == 3 ? 1 : -1, down = side < 2 ? -1 : 1, at = (side * steps + i) * 2;
            points[at] = right * (half - corner) + (float) Math.cos(angle) * corner;
            points[at + 1] = down * (half - corner) + (float) Math.sin(angle) * corner;
        }
        return points;
    }

    /** All of it, as quads. */
    public static float[] area(float half, float corner) {
        var points = outline(half, corner);
        // Each quad has the middle and three points one after another.
        var corners = new float[points.length * 2];
        for (int i = 0; i < points.length; i += 4) for (int k = 0; k < 6; k++) corners[i * 2 + 2 + k] = points[(i + k) % points.length];
        return corners;
    }

    /** A line around it. */
    public static float[] edge(float half, float corner, float wide) {
        float[] inner = outline(half, corner), outer = outline(half + wide, corner == 0 ? 0 : corner + wide);
        var corners = new float[inner.length * 4];
        for (int i = 0; i < inner.length; i += 2) {
            int next = (i + 2) % inner.length;
            System.arraycopy(new float[]{inner[i], inner[i + 1], outer[i], outer[i + 1], outer[next], outer[next + 1], inner[next], inner[next + 1]}, 0, corners, i * 4, 8);
        }
        return corners;
    }
}
