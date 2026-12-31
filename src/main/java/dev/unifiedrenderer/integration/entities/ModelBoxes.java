package dev.unifiedrenderer.integration.entities;

import dev.unifiedrenderer.game.Models;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.SpriteCoordinateExpander;
import net.minecraft.client.renderer.texture.UvMapping;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteOrder;
import java.util.List;

/**
 * Writes the boxes that creatures, chests and armor are made of, and the sides of items, with the bytes the game writes. The game turns each corner of a
 * box three times, once for each side it belongs to, and asks for memory vertex by vertex. Here each corner is turned once.
 */
public final class ModelBoxes {
    public static final boolean ENABLED = RenderMode.CURRENT == RenderMode.PLAY && dev.unifiedrenderer.settings.Setting.MODEL_BOXES.on()
            && ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;
    /** Of the game's entity vertices: position, color, texture, overlay, light and normal. */
    public static final int STRIDE = 36;
    /** Of its block vertices: position, color, texture and light. */
    public static final int BLOCK_STRIDE = 28;

    /** A vertex buffer of the game. */
    public interface Target {
        /** @return where to write that many entity vertices, or 0 when it holds another kind */
        long unifiedRenderer$entityVertices(int count);
        /** The same for block vertices. */
        long unifiedRenderer$blockVertices(int count);
    }

    /** A box that remembers its shape. */
    public interface Box { Shape unifiedRenderer$shape(); }

    /**
     * @param corners positions, each once
     * @param corner  for every vertex of every side
     * @param uv      two for every vertex
     * @param normals one for every side of four vertices
     */
    public record Shape(float[] corners, int[] corner, float[] uv, Vector3fc[] normals) {
        /** @return null for sides that do not have four vertices */
        public static Shape of(ModelPart.Polygon[] sides) {
            var corners = new float[sides.length * 12];
            var corner = new int[sides.length * 4];
            var uv = new float[sides.length * 8];
            var normals = new Vector3fc[sides.length];
            int known = 0, vertex = 0;
            for (int side = 0; side < sides.length; side++) {
                if (sides[side].vertices().length != 4) return null;
                normals[side] = sides[side].normal();
                for (var from : sides[side].vertices()) {
                    float x = from.worldX(), y = from.worldY(), z = from.worldZ();
                    int at = 0;
                    while (at < known && !(same(corners[at], x) && same(corners[at + 1], y) && same(corners[at + 2], z))) at += 3;
                    if (at == known) {
                        corners[known++] = x;
                        corners[known++] = y;
                        corners[known++] = z;
                    }
                    corner[vertex] = at;
                    uv[vertex * 2] = from.u();
                    uv[vertex++ * 2 + 1] = from.v();
                }
            }
            return new Shape(java.util.Arrays.copyOf(corners, known), corner, uv, normals);
        }

        private static boolean same(float a, float b) { return Float.floatToRawIntBits(a) == Float.floatToRawIntBits(b); }
    }

    private static boolean use = ENABLED;

    private ModelBoxes() {}

    /** For tests that compare. */
    public static void use(boolean own) { use = ENABLED && own; }

    public static boolean active() { return use; }

    /** @return whether all boxes were written; otherwise the game writes them all */
    public static boolean write(List<ModelPart.Cube> boxes, PoseStack.Pose pose, VertexConsumer to, int light, int overlay, int color) {
        // A chest is one picture of many in an atlas.
        if (to instanceof SpriteCoordinateExpander picture) return Models.behind(picture) instanceof Target target && write(boxes, pose, target, Models.place(picture), light, overlay, color);
        return to instanceof Target target && write(boxes, pose, target, null, light, overlay, color);
    }

    private static boolean write(List<ModelPart.Cube> boxes, PoseStack.Pose pose, Target target, UvMapping picture, int light, int overlay, int color) {
        int vertices = 0, most = 0;
        for (int i = 0; i < boxes.size(); i++) {
            var shape = ((Box) boxes.get(i)).unifiedRenderer$shape();
            if (shape == null) return false;
            vertices += shape.corner.length;
            most = Math.max(most, shape.corners.length);
        }
        if (vertices == 0) return true;
        long to = target.unifiedRenderer$entityVertices(vertices);
        if (to == 0) return false;
        var turned = new float[most];
        for (int i = 0; i < boxes.size(); i++) to = write(((Box) boxes.get(i)).unifiedRenderer$shape(), pose, picture, turned, to, light, overlay, color);
        return true;
    }

    /** @return whether the side of an item or a block was written */
    public static boolean write(PoseStack.Pose pose, BakedQuad quad, QuadInstance instance, Target target) {
        boolean entity = true;
        long to = target.unifiedRenderer$entityVertices(4);
        if (to == 0) {
            entity = false;
            to = target.unifiedRenderer$blockVertices(4);
            if (to == 0) return false;
        }
        var vector = new Vector3f();
        int normal = 0;
        if (entity) {
            pose.transformNormal(quad.direction().getUnitVec3f(), vector);
            normal = signed(vector.x) | signed(vector.y) << 8 | signed(vector.z) << 16;
        }
        var matrix = pose.pose();
        int emission = quad.materialInfo().lightEmission(), overlay = instance.overlayCoords();
        for (int i = 0; i < 4; i++) {
            matrix.transformPosition(switch (i) { case 0 -> quad.position0(); case 1 -> quad.position1(); case 2 -> quad.position2(); default -> quad.position3(); }, vector);
            long uv = switch (i) { case 0 -> quad.packedUV0(); case 1 -> quad.packedUV1(); case 2 -> quad.packedUV2(); default -> quad.packedUV3(); };
            MemoryUtil.memPutFloat(to, vector.x);
            MemoryUtil.memPutFloat(to + 4, vector.y);
            MemoryUtil.memPutFloat(to + 8, vector.z);
            MemoryUtil.memPutInt(to + 12, abgr(Models.color(instance, i)));
            MemoryUtil.memPutFloat(to + 16, UVPair.unpackU(uv));
            MemoryUtil.memPutFloat(to + 20, UVPair.unpackV(uv));
            int light = instance.getLightCoordsWithEmission(i, emission);
            if (entity) {
                MemoryUtil.memPutInt(to + 24, overlay);
                MemoryUtil.memPutInt(to + 28, light);
                MemoryUtil.memPutInt(to + 32, normal);
                to += STRIDE;
            } else {
                MemoryUtil.memPutInt(to + 24, light);
                to += BLOCK_STRIDE;
            }
        }
        return true;
    }

    /** @param picture where the texture lies in its atlas, or null. @return the address after the last vertex */
    static long write(Shape shape, PoseStack.Pose pose, UvMapping picture, float[] turned, long to, int light, int overlay, int color) {
        var matrix = pose.pose();
        var vector = new Vector3f();
        var corners = shape.corners;
        for (int i = 0; i < corners.length; i += 3) {
            matrix.transformPosition(corners[i], corners[i + 1], corners[i + 2], vector);
            turned[i] = vector.x;
            turned[i + 1] = vector.y;
            turned[i + 2] = vector.z;
        }
        int abgr = abgr(color), vertex = 0;
        for (var side : shape.normals) {
            pose.transformNormal(side, vector);
            int normal = signed(vector.x) | signed(vector.y) << 8 | signed(vector.z) << 16;
            for (int end = vertex + 4; vertex < end; vertex++, to += STRIDE) {
                int at = shape.corner[vertex];
                MemoryUtil.memPutFloat(to, turned[at]);
                MemoryUtil.memPutFloat(to + 4, turned[at + 1]);
                MemoryUtil.memPutFloat(to + 8, turned[at + 2]);
                MemoryUtil.memPutInt(to + 12, abgr);
                float u = shape.uv[vertex * 2], v = shape.uv[vertex * 2 + 1];
                MemoryUtil.memPutFloat(to + 16, picture == null ? u : picture.getU(u));
                MemoryUtil.memPutFloat(to + 20, picture == null ? v : picture.getV(v));
                MemoryUtil.memPutInt(to + 24, overlay);
                MemoryUtil.memPutInt(to + 28, light);
                MemoryUtil.memPutInt(to + 32, normal);
            }
        }
        return to;
    }

    private static int abgr(int argb) { return argb & 0xff00ff00 | argb >> 16 & 0xff | (argb & 0xff) << 16; }

    private static int signed(float value) { return (int) (Math.clamp(value, -1f, 1f) * 127) & 255; }
}
