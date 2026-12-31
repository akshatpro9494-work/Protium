package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.WorldState;
import net.minecraft.client.Minecraft;
import net.minecraft.util.ARGB;
import org.joml.Matrix4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;

/**
 * One frame of the vanilla world border, as WorldBorderRenderer.render would draw it: the uploaded POSITION_TEX mesh
 * moved into camera-relative space on the CPU in double precision (measured closer to Iris than folding the offset into
 * the model view, with or without FMA), the tint and alpha as the vertex color
 * (Iris's color modulator for a format without color), a full lightmap (Iris's default for a format without UV2), and
 * the directions closer than the render distance, each six indices at 6 * get2DDataValue.
 */
record WorldBorderDraw(byte[] vertices, List<Integer> directions, Matrix4f textureMatrix, Map<String, Object> evidence) {


    private static final int SOURCE_STRIDE = 20, QUAD_VERTICES = 4, DIRECTIONS = 4;
    private static final float FULL_LIGHT = 240f;

    /** Null when vanilla would draw nothing this frame. */
    static WorldBorderDraw of(Minecraft client, MinecraftFrameInputs.Snapshot frame) {
        var level = client.gameRenderer.gameRenderState().levelRenderState;
        var state = level.worldBorderRenderState;
        if (!(state.alpha > 0)) return null;
        var camera = level.cameraRenderState.pos;
        double distance = client.options.getEffectiveRenderDistance() * 16.0;
        var directions = state.closestBorder(camera.x, camera.z).stream()
                .filter(side -> side.distance() < distance).map(side -> side.direction().get2DDataValue()).toList();
        if (directions.isEmpty()) return null;
        // The game rebuilds a changed mesh only while it draws the world, which is later, or never on a native frame.
        WorldState.prepareBorder(client.levelRenderer.worldBorderRenderer(), state, camera, distance, level.cameraRenderState.depthFar);
        var geometry = (WorldBorderGeometry) client.levelRenderer.worldBorderRenderer();
        byte[] source = geometry.unifiedRenderer$borderVertices();
        if (source == null || source.length != SOURCE_STRIDE * QUAD_VERTICES * DIRECTIONS)
            throw new IllegalStateException("The world border mesh was not prepared this frame");
        double x = geometry.unifiedRenderer$originX() - camera.x, y = -camera.y, z = geometry.unifiedRenderer$originZ() - camera.z;
        float red = ARGB.red(state.tint) / 255f, green = ARGB.green(state.tint) / 255f, blue = ARGB.blue(state.tint) / 255f,
                alpha = (float) state.alpha;
        var input = ByteBuffer.wrap(source).order(ByteOrder.LITTLE_ENDIAN);
        var output = ByteBuffer.allocate(source.length / SOURCE_STRIDE * NativePackWeather.STRIDE).order(ByteOrder.LITTLE_ENDIAN);
        for (int p = 0; p < source.length; p += SOURCE_STRIDE) {
            output.putFloat((float) (input.getFloat(p) + x)).putFloat((float) (input.getFloat(p + 4) + y))
                    .putFloat((float) (input.getFloat(p + 8) + z)).putFloat(1);
            output.putFloat(input.getFloat(p + 12)).putFloat(input.getFloat(p + 16)).putFloat(0).putFloat(1);
            output.putFloat(red).putFloat(green).putFloat(blue).putFloat(alpha);
            output.putFloat(FULL_LIGHT).putFloat(FULL_LIGHT).putFloat(0).putFloat(1);
        }
        var pinned = TestTools.pinned();
        float scroll = (float) ((pinned != null ? pinned.borderMillis() : net.minecraft.util.Util.getMillis()) % 3000L) / 3000f;
        return new WorldBorderDraw(output.array(), directions, new Matrix4f().translation(scroll, scroll, 0),
                Map.of("kind", "world-border", "directions", directions, "tint", state.tint, "alpha", state.alpha,
                        "scroll", scroll, "bounds", List.of(state.minX, state.maxX, state.minZ, state.maxZ)));
    }
}
