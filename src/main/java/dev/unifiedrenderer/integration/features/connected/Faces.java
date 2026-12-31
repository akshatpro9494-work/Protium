package dev.unifiedrenderer.integration.features.connected;

import net.minecraft.client.model.geom.builders.UVPair;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.Direction;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/** Faces of models with another texture, or cut into quarters of their texture. */
final class Faces {
    /** Where right and down of a texture point that lies on a face as the game puts it, in the order of the faces. */
    private static final Direction[] RIGHT = {Direction.EAST, Direction.EAST, Direction.WEST, Direction.EAST, Direction.SOUTH, Direction.NORTH};
    private static final Direction[] DOWN = {Direction.NORTH, Direction.SOUTH, Direction.DOWN, Direction.DOWN, Direction.DOWN, Direction.DOWN};

    private Faces() {}

    private static float across(TextureAtlasSprite sprite, long uv) { return (UVPair.unpackU(uv) - sprite.getU0()) / (sprite.getU1() - sprite.getU0()); }
    private static float along(TextureAtlasSprite sprite, long uv) { return (UVPair.unpackV(uv) - sprite.getV0()) / (sprite.getV1() - sprite.getV0()); }

    /** The same place on the block and on the texture. */
    static BakedQuad with(BakedQuad quad, TextureAtlasSprite sprite, BakedQuad.MaterialInfo material) {
        var from = quad.materialInfo().sprite();
        var uv = new long[4];
        for (int i = 0; i < 4; i++) uv[i] = UVPair.pack(sprite.getU(across(from, quad.packedUV(i))), sprite.getV(along(from, quad.packedUV(i))));
        return new BakedQuad(quad.position0(), quad.position1(), quad.position2(), quad.position3(), uv[0], uv[1], uv[2], uv[3], quad.direction(), material);
    }

    /** The part of a face that shows one quarter of its texture, or null if it shows nothing of it. The texture must lie straight on it. */
    static BakedQuad quarter(BakedQuad quad, TextureAtlasSprite sprite, BakedQuad.MaterialInfo material, boolean right, boolean down) {
        var from = quad.materialInfo().sprite();
        float[] u = new float[4], v = new float[4];
        float lowU = Float.MAX_VALUE, lowV = Float.MAX_VALUE, highU = -Float.MAX_VALUE, highV = -Float.MAX_VALUE;
        for (int i = 0; i < 4; i++) {
            lowU = Math.min(lowU, u[i] = across(from, quad.packedUV(i)));
            lowV = Math.min(lowV, v[i] = along(from, quad.packedUV(i)));
            highU = Math.max(highU, u[i]);
            highV = Math.max(highV, v[i]);
        }
        float startU = right ? Math.max(lowU, .5f) : lowU, endU = right ? highU : Math.min(highU, .5f), startV = down ? Math.max(lowV, .5f) : lowV, endV = down ? highV : Math.min(highV, .5f);
        if (endU - startU < 1e-4f || endV - startV < 1e-4f) return null;
        var place = new Vector3f[4];
        var uv = new long[4];
        for (int i = 0; i < 4; i++) {
            float toU = u[i] - lowU < highU - u[i] ? startU : endU, toV = v[i] - lowV < highV - v[i] ? startV : endV;
            // From this corner along the two edges that meet in it.
            Vector3fc here = quad.position(i), next = quad.position(i + 1 & 3), before = quad.position(i + 3 & 3);
            boolean nextIsAcross = Math.abs(u[i + 1 & 3] - u[i]) > Math.abs(v[i + 1 & 3] - v[i]);
            var acrossTo = nextIsAcross ? next : before;
            var alongTo = nextIsAcross ? before : next;
            place[i] = new Vector3f(here).add(new Vector3f(acrossTo).sub(here).mul(Math.abs(toU - u[i]) / (highU - lowU))).add(new Vector3f(alongTo).sub(here).mul(Math.abs(toV - v[i]) / (highV - lowV)));
            uv[i] = UVPair.pack(sprite.getU(toU), sprite.getV(toV));
        }
        return new BakedQuad(place[0], place[1], place[2], place[3], uv[0], uv[1], uv[2], uv[3], quad.direction(), material);
    }

    /** Right and down of the texture as directions in the world. */
    static Direction[] axes(BakedQuad quad) {
        var sprite = quad.materialInfo().sprite();
        long corner = quad.packedUV(0), next = quad.packedUV(1), last = quad.packedUV(3);
        float u1 = across(sprite, next) - across(sprite, corner), v1 = along(sprite, next) - along(sprite, corner), u2 = across(sprite, last) - across(sprite, corner), v2 = along(sprite, last) - along(sprite, corner);
        float size = u1 * v2 - v1 * u2;
        var face = quad.direction();
        if (Math.abs(size) > 1e-6f) {
            var one = new Vector3f(quad.position1()).sub(quad.position0());
            var two = new Vector3f(quad.position3()).sub(quad.position0());
            var right = nearest(new Vector3f(one).mul(v2 / size).sub(new Vector3f(two).mul(v1 / size)), face.getAxis());
            var down = nearest(new Vector3f(two).mul(u1 / size).sub(new Vector3f(one).mul(u2 / size)), face.getAxis());
            if (right.getAxis() != down.getAxis()) return new Direction[]{right, down};
        }
        return new Direction[]{RIGHT[face.ordinal()], DOWN[face.ordinal()]};
    }

    private static Direction nearest(Vector3f way, Direction.Axis without) {
        Direction nearest = null;
        float most = -Float.MAX_VALUE;
        for (var direction : Direction.values()) {
            float along = way.dot(direction.getUnitVec3f());
            if (direction.getAxis() != without && along > most) {
                most = along;
                nearest = direction;
            }
        }
        return nearest;
    }

    /** Whether it covers a whole side of the block. */
    static boolean full(BakedQuad quad) {
        float low = 1, high = 0;
        for (var axis : new Direction[]{RIGHT[quad.direction().ordinal()], DOWN[quad.direction().ordinal()]}) {
            low = 1;
            high = 0;
            for (int i = 0; i < 4; i++) {
                float at = Math.abs(quad.position(i).dot(axis.getUnitVec3f()));
                low = Math.min(low, at);
                high = Math.max(high, at);
            }
            if (low > 1e-3f || high < 1 - 1e-3f) return false;
        }
        return true;
    }
}
