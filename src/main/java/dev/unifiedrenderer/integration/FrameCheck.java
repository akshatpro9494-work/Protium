package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.WorldState;
import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import net.minecraft.client.Minecraft;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import org.joml.Vector4f;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Test only: looks at every world image that is about to reach the screen and reports black and blank ones, and at the
 * pack's kept linear color for values that are not finite. Off unless a tour asks for it; it reads frames back.
 */
public final class FrameCheck {
    private static final int STEP = 4, COLUMNS = 16, ROWS = 9, BUFFERS = 4;
    /** Channels that differ by less than this over a whole tile make the tile flat. */
    private static final int FLAT = 2;
    private static boolean enabled, dark, blackout;
    private static boolean failure, brokenDraw;
    private static java.util.Map<String, UniformBlockWriter.Value> uniforms = java.util.Map.of();
    private static long frame, resolved;
    private static final ArrayDeque<GpuBuffer> images = new ArrayDeque<>(), histories = new ArrayDeque<>();
    private static final List<String> problems = new ArrayList<>();
    private static long checked, nonFiniteChecked, bossFogFrames, noTerrainFrames, coveredFrames;

    private FrameCheck() {}

    public static void enable() { enabled = true; }

    /** Scenes that may be black, such as blindness or a camera inside a block. Values that are not finite still count. */
    public static void allowDark(boolean allowed) { dark = allowed; }

    /** Replaces the next world image with black, to show that the check sees what the screen would. */
    public static void breakNextFrame() { blackout = true; }

    /** Makes the next native frame fail after it was recorded, to show what a failure costs. */
    public static void failNextFrame() { failure = enabled; }
    static void failIfAsked() {
        if (!failure) return;
        failure = false;
        throw new IllegalStateException("The tour asked this frame to fail");
    }

    /** Leaves out the next feature draw as if it could not be drawn. */
    public static void breakNextDraw() { brokenDraw = enabled; }
    public static boolean takeBrokenDraw() {
        boolean asked = brokenDraw;
        brokenDraw = false;
        return asked;
    }

    static void uniforms(java.util.Map<String, UniformBlockWriter.Value> values) { if (enabled) uniforms = values; }
    /** First component of a scene uniform of the latest native frame, or NaN. */
    public static double uniform(String name) {
        return switch (uniforms.get(name)) {
            case null -> Double.NaN;
            case UniformBlockWriter.FloatValue value -> value.components()[0];
            case UniformBlockWriter.IntValue value -> value.components()[0];
            case UniformBlockWriter.UIntValue value -> value.components()[0];
            case UniformBlockWriter.BoolValue value -> value.components()[0] ? 1 : 0;
        };
    }

    /** Problems found since the last call. */
    public static List<String> takeProblems() {
        var found = List.copyOf(problems);
        problems.clear();
        return found;
    }

    /** The latest frame handed to the check. */
    public static long latest() { return frame; }
    /** True once every image up to {@code number} has been looked at. */
    public static boolean resolved(long number) { return resolved >= number; }
    public static long checkedFrames() { return checked; }
    public static long checkedHistories() { return nonFiniteChecked; }
    /** Blank frames of the game itself while a boss bar with world fog is up: it then draws no sky and little else. */
    public static long bossFogFrames() { return bossFogFrames; }
    /** One-colored images the game drew before any terrain was there to draw or had begun to fade in. */
    public static long noTerrainFrames() { return noTerrainFrames; }
    /** Blank frames of the game below the loading screen of the shaders, which nobody sees. */
    public static long coveredFrames() { return coveredFrames; }

    /** The world and its outline are drawn and the GUI is not. {@code targets} is null when the game drew the world. */
    static void afterWorld(NativeOverworldTargets targets) {
        var game = Minecraft.getInstance();
        // The loading screen covers whatever the world shows.
        if (!enabled || game.level == null || game.gui.screen() instanceof net.minecraft.client.gui.screens.LevelLoadingScreen) return;
        frame++;
        boolean expectDark = dark;
        String kind = targets == null ? "vanilla (" + LiveWorldRenderer.instance().status().vanillaReason() + ")" : "native";
        var screen = (VulkanGpuTexture) Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture();
        if (blackout) {
            RenderSystem.getDevice().createCommandEncoder().clearColorTexture(screen, new Vector4f(0, 0, 0, 1));
            blackout = false;
        }
        long number = frame;
        boolean bossFog = targets == null && game.gui.hud.getBossOverlay().shouldCreateWorldFog();
        boolean noTerrain = targets == null && !terrainShows(game);
        boolean covered = targets == null && game.gui.overlay() instanceof ShaderLoadingScreen above && above.opaque();
        String scene = targets == null ? scene(game, noTerrain) : "";
        read(screen, images, data -> {
            checked++;
            resolved = number;
            if (!expectDark) image(data, screen.getWidth(0), screen.getHeight(0), kind + " frame " + number + scene, bossFog, noTerrain, covered);
        });
        if (targets == null) return;
        var kept = targets.keptColor((int) (frame % Math.max(1, targets.keptColors())));
        if (kept == null || kept.getFormat() != GpuFormat.RGBA16_FLOAT && kept.getFormat() != GpuFormat.RG11B10_FLOAT) return;
        read(kept, histories, data -> {
            nonFiniteChecked++;
            int bad = nonFinite(data, kept.getFormat());
            if (bad != 0) problems.add("native frame " + number + ": " + bad + " sampled texels of " + kept.getLabel() + " are not finite");
        });
    }

    /** What the game drew from, for the report of a black frame. */
    private static String scene(Minecraft game, boolean noTerrain) {
        var camera = game.gameRenderer.gameRenderState().levelRenderState.cameraRenderState;
        var color = camera.fogData.color;
        int sections = 0, drawn = 0;
        for (var section : game.levelRenderer.visibleSections()) {
            sections++;
            if (section.getSectionMesh().hasRenderableLayers()) drawn++;
        }
        return String.format(" (no terrain %s, fog %.3f %.3f %.3f, sections %d drawn %d, camera %s, chunk %s, overlay %s)", noTerrain, color.x, color.y, color.z, sections, drawn,
                camera.blockPos.toShortString(), game.level.getChunkSource().hasChunk(camera.blockPos.getX() >> 4, camera.blockPos.getZ() >> 4), game.gui.overlay() != null);
    }

    /** Vanilla draws a new section in the color of the fog and fades it in over this option's time. */
    private static boolean terrainShows(Minecraft game) {
        long now = net.minecraft.util.Util.getMillis(), fade = WorldState.fade(game.options.chunkSectionFadeInTime().get());
        for (var section : game.levelRenderer.visibleSections())
            if (section.getSectionMesh().hasRenderableLayers() && WorldState.visibility(section, now, fade) >= 0.1f) return true;
        return false;
    }

    private static void read(VulkanGpuTexture source, ArrayDeque<GpuBuffer> pool, java.util.function.Consumer<ByteBuffer> use) {
        long bytes = (long) source.getWidth(0) * source.getHeight(0) * source.getFormat().blockSize();
        var device = RenderSystem.getDevice();
        var buffer = pool.poll();
        if (buffer != null && buffer.size() != bytes) {
            buffer.close();
            buffer = null;
        }
        // Skipping a frame would hide exactly the one that is broken, so the pool grows to the frames in flight.
        if (buffer == null) buffer = device.createBuffer(() -> "Unified frame check", GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, bytes);
        var target = buffer;
        Gpu.copy(device.createCommandEncoder(), source, target, 0, () -> {
            try (var mapped = target.map(true, false)) {
                use.accept(mapped.data().order(ByteOrder.LITTLE_ENDIAN));
            }
            if (enabled && pool.size() < BUFFERS) pool.add(target);
            else target.close();
        }, 0);
    }

    private static void image(ByteBuffer data, int width, int height, String name, boolean bossFog, boolean noTerrain, boolean covered) {
        var verdict = verdict(data, width, height);
        if (bossFog && "blank".equals(verdict)) bossFogFrames++;
        else if (noTerrain && "blank".equals(verdict)) noTerrainFrames++;
        else if (covered && "blank".equals(verdict)) coveredFrames++;
        else if (verdict != null) problems.add(name + ": " + verdict + String.format(" #%06x", Integer.reverseBytes(data.getInt(0)) >>> 8));
    }

    /** Null for an ordinary RGBA8 image, otherwise what is wrong with it. */
    static String verdict(ByteBuffer data, int width, int height) {
        int flat = 0;
        long black = 0, samples = 0;
        for (int row = 0; row < ROWS; row++)
            for (int column = 0; column < COLUMNS; column++) {
                int lr = 255, lg = 255, lb = 255, hr = 0, hg = 0, hb = 0;
                for (int y = height * row / ROWS; y < height * (row + 1) / ROWS; y += STEP)
                    for (int x = width * column / COLUMNS; x < width * (column + 1) / COLUMNS; x += STEP) {
                        int pixel = data.getInt((y * width + x) * 4), r = pixel & 255, g = pixel >> 8 & 255, b = pixel >> 16 & 255;
                        samples++;
                        if ((pixel & 0xFFFFFF) == 0) black++;
                        lr = Math.min(lr, r); lg = Math.min(lg, g); lb = Math.min(lb, b);
                        hr = Math.max(hr, r); hg = Math.max(hg, g); hb = Math.max(hb, b);
                    }
                if (hr - lr < FLAT && hg - lg < FLAT && hb - lb < FLAT) flat++;
            }
        if (black * 100 >= samples * 98) return "black";
        if (flat == ROWS * COLUMNS) return "blank";
        return null;
    }

    static int nonFinite(ByteBuffer data, GpuFormat format) {
        int bad = 0;
        if (format == GpuFormat.RGBA16_FLOAT) {
            for (int at = 0; at + 8 <= data.limit(); at += 8 * STEP * STEP) {
                long texel = data.getLong(at);
                for (int channel = 0; channel < 4; channel++, texel >>>= 16)
                    if ((texel & 0x7C00) == 0x7C00) { bad++; break; }
            }
        } else for (int at = 0; at + 4 <= data.limit(); at += 4 * STEP * STEP) {
            int texel = data.getInt(at);
            if ((texel & 0x7C0) == 0x7C0 || (texel & 0x3E0000) == 0x3E0000 || (texel & 0xF8000000) == 0xF8000000) bad++;
        }
        return bad;
    }

    /** Once the renderer is idle; readbacks still in flight close their own buffers. */
    public static void close() {
        enabled = false;
        images.forEach(GpuBuffer::close);
        histories.forEach(GpuBuffer::close);
        images.clear();
        histories.clear();
    }
}
