package dev.unifiedrenderer.integration.inputs;

import dev.unifiedrenderer.integration.scene.LegacyTerrainPosition;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4fc;
import org.joml.Vector3dc;
import org.joml.Vector3fc;
import org.joml.Vector4f;

import java.util.ArrayList;
import java.util.List;

/** Which terrain sections and entities can cast a shadow the player sees, by the rule the pack asks for. */
public final class LegacyShadowCulling {
    public enum Mode {
        /** Everything within the shadow distance. */
        DISTANCE,
        /** Within the shadow distance, whatever lies between the view and the light. */
        VIEW,
        /** As {@code VIEW}, and all terrain within the pack's voxel distance. */
        SAFE_ZONE;

        /** @param culling {@code shadow.culling} of shaders.properties; the last of several counts, as in Iris */
        public static Mode of(String culling, boolean geometryShader) {
            return switch (culling == null ? "" : culling.strip()) {
                case "false" -> DISTANCE;
                case "true" -> VIEW;
                case "reversed", "safe_zone" -> SAFE_ZONE;
                default -> geometryShader ? DISTANCE : VIEW;
            };
        }
    }

    // A section has half-extent 8. The reference pads the terrain visibility query by 1.125 blocks.
    private static final float SECTION_RADIUS = 9.125f;

    private record Plane(double x, double y, double z, double offset) {
        double along(Vector3fc direction) {
            return x * direction.x() + y * direction.y() + z * direction.z();
        }

        Plane combine(double weight, Plane other, double otherWeight) {
            return new Plane(weight * x + otherWeight * other.x, weight * y + otherWeight * other.y,
                    weight * z + otherWeight * other.z, weight * offset + otherWeight * other.offset);
        }

        boolean mayContain(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
            return x * (x < 0 ? minX : maxX) + y * (y < 0 ? minY : maxY)
                    + z * (z < 0 ? minZ : maxZ) + offset >= 0;
        }
    }

    private final double x, y, z;
    private final LegacyTerrainPosition.Camera terrainCamera;
    private final Mode mode;
    private final float terrainRange, voxelRange, entityRange, viewDistance;
    private final Plane[] casterPlanes;

    /**
     * @param voxelDistance used by {@link Mode#SAFE_ZONE} only
     * @param viewDistance the game's render distance in blocks; no shadow distance beyond it counts in the other modes
     */
    public LegacyShadowCulling(Mode mode, LegacyShadowInputs.Policy policy, float voxelDistance, int viewDistance, Vector3dc camera,
                               Matrix4fc cameraClip, Vector3fc towardLight) {
        if (!Float.isFinite(voxelDistance) || voxelDistance < 0 || !camera.isFinite()
                || !cameraClip.isFinite() || !towardLight.isFinite() || towardLight.lengthSquared() <= 0)
            throw new IllegalArgumentException("Invalid selected shadow culling inputs");
        this.mode = mode; this.viewDistance = viewDistance;
        x = camera.x();
        y = camera.y();
        z = camera.z();
        terrainCamera = LegacyTerrainPosition.camera(x, y, z);
        float terrain = policy.terrainDistanceMultiplier(), entity = terrain * policy.entityDistanceMultiplier();
        terrainRange = range(policy.distance(), terrain, viewDistance);
        entityRange = range(policy.distance(), entity, viewDistance);
        voxelRange = mode == Mode.SAFE_ZONE ? voxelDistance * safeZoneMultiplier(terrain) : -1;
        if (Float.isNaN(terrainRange) || Float.isNaN(entityRange) || !Float.isFinite(voxelRange))
            throw new IllegalArgumentException("Selected shadow distances overflow");
        casterPlanes = mode == Mode.DISTANCE ? new Plane[0] : sweep(cameraClip, towardLight);
    }

    /** Infinite where Iris leaves the distance to the terrain the game has. */
    private float range(float distance, float multiplier, int viewDistance) {
        if (mode == Mode.SAFE_ZONE) return distance * safeZoneMultiplier(multiplier);
        // A negative multiplier stands for the user's shadow distance, 32 chunks unless changed.
        float range = multiplier < 0 && mode == Mode.VIEW ? 512 : distance * multiplier;
        boolean unbounded = mode == Mode.VIEW ? range >= viewDistance : range <= 0 || range > viewDistance;
        return unbounded ? Float.POSITIVE_INFINITY : range;
    }

    private static float safeZoneMultiplier(float multiplier) {
        return multiplier < 0 ? 1 : multiplier;
    }

    /** Section center expressed in world blocks. */
    public boolean terrainSectionVisible(int centerX, int centerY, int centerZ) {
        return terrainColumnVisible(centerX, centerZ, centerY, centerY);
    }

    /** Whether a column can cast a shadow for some view from here, or from {@code margin} blocks away. */
    public boolean near(int centerX, int centerZ, int margin) {
        double range = Math.max(terrainRange, voxelRange) + SECTION_RADIUS + margin;
        return Math.abs(centerX - x) <= range && Math.abs(centerZ - z) <= range;
    }

    /** False only if no section of the column is visible. The heights are those of its lowest and its highest center. */
    public boolean terrainColumnVisible(int centerX, int centerZ, int lowest, int highest) {
        float rx = relative(centerX, terrainCamera.x()), rz = relative(centerZ, terrainCamera.z());
        float minX = rx - SECTION_RADIUS, minY = relative(lowest, terrainCamera.y()) - SECTION_RADIUS, minZ = rz - SECTION_RADIUS;
        float maxX = rx + SECTION_RADIUS, maxY = relative(highest, terrainCamera.y()) + SECTION_RADIUS, maxZ = rz + SECTION_RADIUS;
        if (!RenderCircle.holds(terrainCamera, viewDistance, centerX, centerZ, lowest, highest) || !overlaps(minX, minY, minZ, maxX, maxY, maxZ, terrainRange)) return false;
        return mode == Mode.SAFE_ZONE && overlaps(minX, minY, minZ, maxX, maxY, maxZ, voxelRange)
                || towardView(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /** With a safe zone Iris accepts every entity within the distance. */
    public boolean entityBoxVisible(AABB box) {
        return overlaps((float) box.minX - x, (float) box.minY - y, (float) box.minZ - z,
                (float) box.maxX - x, (float) box.maxY - y, (float) box.maxZ - z, entityRange)
                && (mode == Mode.SAFE_ZONE || towardView((float) (box.minX - x), (float) (box.minY - y), (float) (box.minZ - z),
                        (float) (box.maxX - x), (float) (box.maxY - y), (float) (box.maxZ - z)));
    }

    private boolean towardView(float minX, float minY, float minZ, float maxX, float maxY, float maxZ) {
        for (Plane plane : casterPlanes)
            if (!plane.mayContain(minX, minY, minZ, maxX, maxY, maxZ)) return false;
        return true;
    }

    private static float relative(int center, LegacyTerrainPosition.Axis camera) {
        return (float) (center - camera.integral()) - camera.fraction();
    }

    private static boolean overlaps(double minX, double minY, double minZ,
                                    double maxX, double maxY, double maxZ, double radius) {
        return minX <= radius && minY <= radius && minZ <= radius
                && maxX >= -radius && maxY >= -radius && maxZ >= -radius;
    }

    private static Plane[] sweep(Matrix4fc clip, Vector3fc towardLight) {
        Plane[] base = new Plane[6];
        double[] speed = new double[base.length];
        List<Plane> result = new ArrayList<>(12);
        var coefficients = new Vector4f();
        for (int i = 0; i < base.length; i++) {
            // The source frustum supplies symmetric clip-space planes even on a zero-to-one depth backend.
            clip.frustumPlane(i, coefficients);
            if (!coefficients.isFinite()) throw new IllegalArgumentException("Shadow camera clip planes are degenerate");
            base[i] = new Plane(coefficients.x, coefficients.y, coefficients.z, coefficients.w);
            speed[i] = base[i].along(towardLight);
            if (speed[i] >= 0) result.add(base[i]);
        }
        for (int i = 0; i < base.length; i++) {
            if (speed[i] <= 0) continue;
            for (int j = 0; j < base.length; j++) {
                if (speed[j] >= 0 || i / 2 == j / 2) continue;
                // A caster at p must admit p - t * light inside the view for some t >= 0.
                // Combine the two bounds on t at each silhouette edge. Opposite faces do not share an edge.
                result.add(base[i].combine(-speed[j], base[j], speed[i]));
            }
        }
        return result.toArray(Plane[]::new);
    }
}
