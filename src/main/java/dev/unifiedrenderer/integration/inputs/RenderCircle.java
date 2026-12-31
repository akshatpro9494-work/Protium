package dev.unifiedrenderer.integration.inputs;

import dev.unifiedrenderer.integration.scene.LegacyTerrainPosition.Axis;
import dev.unifiedrenderer.integration.scene.LegacyTerrainPosition.Camera;

/**
 * Sodium 0.9.4 leaves out what lies beyond the render distance in the shadow pass too: a cylinder around the camera.
 * Earlier versions took everything the game had loaded there, and so the light of lamps in the corners of the square.
 */
final class RenderCircle {
    /** From the center of a section to one block outside it. */
    private static final int REACH = 9;

    private RenderCircle() {}

    /** Whether a section between the two heights reaches into the cylinder. All positions are section centers. */
    static boolean holds(Camera camera, float distance, int x, int z, int lowest, int highest) {
        float dx = nearest(camera.x(), x, x), dy = nearest(camera.y(), lowest, highest), dz = nearest(camera.z(), z, z);
        return dx * dx + dz * dz < distance * distance && Math.abs(dy) < distance;
    }

    private static float nearest(Axis camera, int from, int to) {
        return Math.clamp(0, from - REACH - camera.integral(), to + REACH - camera.integral()) - camera.fraction();
    }
}
