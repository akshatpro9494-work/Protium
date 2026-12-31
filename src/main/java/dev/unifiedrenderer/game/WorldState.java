package dev.unifiedrenderer.game;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import dev.unifiedrenderer.integration.mixin.SkyRendererAccess;
import net.minecraft.client.Camera;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.network.chat.Component;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.CloudRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.WorldBorderRenderer;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.state.level.WorldBorderRenderState;
import net.minecraft.client.CloudStatus;
import net.minecraft.util.Util;
import net.minecraft.world.attribute.EnvironmentAttributeProbe;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3fc;
import org.joml.Vector4f;
import org.joml.Vector4fc;

/** What the game says about the world of a frame, where its versions keep it differently. See {@link Gpu}. */
public final class WorldState {
    private static final Vector4f NONE = new Vector4f();

    private WorldState() {}

    /** Whether this frame draws the world. */
    public static boolean drawn(GameRenderState game) { return game.shouldRenderLevel; }

    /** How far the frame is between two ticks of the world. */
    public static float partial(LevelRenderState world) { return world.worldPartialTicks; }

    public static float cameraPartial(CameraRenderState camera) { return camera.cameraEntityPartialTicks; }

    public static boolean wireframe(LevelRenderState world) { return world.renderWireframeTerrain; }

    public static Vector3fc sky(SkyRenderState state) { return state.skyColor; }

    public static Vector3fc sky(EnvironmentAttributeProbe probe, float partial) { return probe.getValue(EnvironmentAttributes.SKY_COLOR, partial); }

    /** How opaque the clouds are, from 0 to 1. */
    public static float cloudAlpha(EnvironmentAttributeProbe probe, float partial) { return probe.getValue(EnvironmentAttributes.CLOUD_COLOR, partial).w(); }

    public static Vector4fc sunrise(SkyRenderState state) { return state.sunriseAndSunsetColor; }

    public static void noSunrise(SkyRenderState state) { state.sunriseAndSunsetColor = NONE; }

    /** The time in which a new section appears, in milliseconds. */
    public static long fade(double seconds) { return Util.toMillis(seconds); }

    /** How much of a section shows while it appears. */
    public static float visibility(SectionRenderDispatcher.RenderSection section, long now, long fade) { return section.getVisibility(now, fade); }

    public static boolean letsLightThrough(BlockState state) { return state.isLightPermeable(); }

    /** Writes the two middle lines of the front of a sign. */
    public static void write(SignBlockEntity sign, String second, String third) {
        sign.updateText(text -> text.asMutable().setLine(1, Component.literal(second)).setLine(2, Component.literal(third)).asImmutable(), SignTextSlot.FRONT);
    }

    /** Makes the game's cloud faces for this frame ready without drawing them. */
    public static void prepareClouds(CloudRenderer clouds, LevelRenderState world, CloudStatus status, int range, Vec3 eye) {
        clouds.prepare(world.cloudColor, status, world.cloudHeight, range, eye, world.gameTime, world.worldPartialTicks);
    }

    /** Makes the game's faces of the world border ready without drawing them. */
    public static void prepareBorder(WorldBorderRenderer border, WorldBorderRenderState state, Vec3 eye, double distance, float far) {
        border.prepare(state, eye, distance, far);
    }

    /** What the eye is in. */
    public static FogType around(Camera camera) { return camera.getFogType(); }

    /** The game's dark disc below the horizon, or null where the sky has none: here it is no disc any more, and Iris leaves it out with a pack. */
    public static GpuBuffer darkBelow(SkyRendererAccess game, SkyRenderState state) { return null; }
}
