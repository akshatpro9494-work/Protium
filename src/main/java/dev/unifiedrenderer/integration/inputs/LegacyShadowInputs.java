package dev.unifiedrenderer.integration.inputs;

import dev.unifiedrenderer.game.Models;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.math.Axis;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import org.joml.Matrix4f;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** Orthographic legacy shadow uniforms using the selected pack and actual rendered camera/light inputs. */
public final class LegacyShadowInputs {
    private static final Map<String, String> TYPES = Map.of(
            "shadowModelView", "mat4", "shadowModelViewInverse", "mat4",
            "shadowProjection", "mat4", "shadowProjectionInverse", "mat4");

    public record Policy(float distance, int resolution, float interval, float nearPlane, float farPlane,
                         float terrainDistanceMultiplier, float entityDistanceMultiplier) {
        public Policy {
            finite(distance, interval, nearPlane, farPlane, terrainDistanceMultiplier, entityDistanceMultiplier);
            if (distance <= 0 || distance > 32_768 || resolution <= 0 || resolution > 32_768
                    || interval < 0 || nearPlane >= farPlane || nearPlane == -1 || farPlane == -1
                    || terrainDistanceMultiplier < -1 || entityDistanceMultiplier < 0) {
                throw new IllegalArgumentException("Unsupported selected orthographic shadow policy");
            }
        }
    }

    private LegacyShadowInputs() { }

    public static Map<String, String> supportedTypes() { return TYPES; }

    public static Map<String, UniformBlockWriter.Value> evaluate(Policy policy, double cameraX, double cameraY,
                                                                 double cameraZ, float shadowAngle, float sunPath,
                                                                 Optional<LegacyCelestialInputs.EndContext> end,
                                                                 boolean referenceZeroToOne) {
        Objects.requireNonNull(policy, "selected shadow policy");
        Objects.requireNonNull(end, "actual End shadow context");
        finite((float) cameraX, (float) cameraY, (float) cameraZ, shadowAngle, sunPath);
        if (shadowAngle < 0 || shadowAngle > 1) throw new IllegalArgumentException("Shadow angle must be a wrapped turn");

        var pose = new PoseStack();
        var flash = end.filter(LegacyCelestialInputs.EndContext::shadows);
        if (flash.isPresent()) {
            var direction = flash.orElseThrow().flash().orElseThrow(
                    () -> new IllegalArgumentException("Selected End shadows require an actual End flash state"));
            Models.turn(pose, Axis.XP, 0f - direction.xAngle());
            Models.turn(pose, Axis.YP, direction.yAngle());
        } else {
            float turn = shadowAngle < 0.25f ? shadowAngle + 0.75f : shadowAngle - 0.25f;
            Models.turn(pose, Axis.XP, 90f);
            Models.turn(pose, Axis.ZP, -360f * turn);
            Models.turn(pose, Axis.XP, sunPath);
        }
        var view = pose.last().pose();
        if (policy.interval() != 0) {
            view.translate(gridOffset(cameraX, policy.interval()), gridOffset(cameraY, policy.interval()),
                    gridOffset(cameraZ, policy.interval()));
        }
        // The source-facing depth convention comes from the observed reference device, not the candidate device.
        float extent = 2 * policy.distance();
        var projection = new Matrix4f().setOrthoSymmetric(extent, extent, policy.nearPlane(), policy.farPlane(), referenceZeroToOne);
        return Map.of("shadowModelView", matrix(view), "shadowModelViewInverse", matrix(new Matrix4f(view).invert()),
                "shadowProjection", matrix(projection), "shadowProjectionInverse", matrix(new Matrix4f(projection).invert()));
    }

    static float gridOffset(double coordinate, float interval) {
        return (float) coordinate % interval - interval / 2f;
    }

    /** Convert the reference device's forward projection to the legacy shader clip interval. */
    public static Matrix4f shaderProjection(Matrix4f deviceProjection, boolean deviceZeroToOne) {
        var projection = new Matrix4f(deviceProjection);
        if (deviceZeroToOne) {
            projection.m02(2 * projection.m02() - projection.m03());
            projection.m12(2 * projection.m12() - projection.m13());
            projection.m22(2 * projection.m22() - projection.m23());
            projection.m32(2 * projection.m32() - projection.m33());
        }
        return projection;
    }

    private static UniformBlockWriter.FloatValue matrix(Matrix4f source) {
        float[] values = source.get(new float[16]);
        finite(values);
        return UniformBlockWriter.floats(values);
    }

    private static void finite(float... values) {
        for (float value : values) {
            if (!Float.isFinite(value)) throw new IllegalArgumentException("Actual shadow input/result is nonfinite");
        }
    }
}
