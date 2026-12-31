package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * On-screen presentation of the native pack image: always while playing, and for test captures on request.
 *
 * <p>The renderer offers a finished frame; just before {@code render3dHud} that frame is copied into the game's own world
 * color target, so the vanilla HUD and screen effects compose over it and the swapchain presents it unchanged. No second
 * device, swapchain or CPU image upload is involved. The pack draws the first-person hand itself, so the vanilla hand is
 * skipped on presented frames. Frames without a native image keep the vanilla output.
 */
public final class NativePresentation {
    private static final boolean LABELLED = Boolean.getBoolean("unifiedrenderer.present");
    public static final boolean ENABLED = LABELLED || RenderMode.CURRENT == RenderMode.PLAY;
    /** Replaces packFinal with {@link #testPattern} before presenting: orientation, exact bytes and viewport checks. */
    static final boolean TEST_IMAGE = ENABLED && Boolean.getBoolean("unifiedrenderer.presentTestImage");
    /** Reads the presented world target back for the comparison against packFinal (capture runs only). */
    static final boolean PROOF = ENABLED && Boolean.getBoolean("unifiedrenderer.presentProof");

    private record Readback(int frame, String boundary, GpuBuffer buffer) {}

    private static NativeOverworldTargets offered, shown;
    private static int offeredFrame;
    private static boolean presented;
    private static List<String> statusLines = List.of();
    private static ByteBuffer pattern;
    private static final List<Readback> readbacks = new ArrayList<>();
    private static final List<Map<String, Object>> receipts = new ArrayList<>();
    private static int pendingReadbacks;

    private NativePresentation() {}

    /** Start of a game frame: nothing is presented until this frame offers an image. */
    public static void beginFrame() {
        offered = shown = null;
        presented = false;
    }

    /** Native frame number {@code frame} finished its final pass after drawing the stages named in {@code ran}. */
    static void offer(NativeOverworldTargets targets, int frame, List<OverworldFrameSchedule.Stage> stages, List<String> ran) {
        if (!ENABLED) return;
        offered = targets;
        offeredFrame = frame;
        if (LABELLED) statusLines = statusLines(stages, ran, frame);
    }

    /** The images of an offered frame go away before it is presented: the game draws this frame. */
    static void withdraw() { offered = null; }

    /** On-screen stage labels. */
    private static List<String> statusLines(List<OverworldFrameSchedule.Stage> stages, List<String> ran, int frame) {
        var notRun = new ArrayList<String>();
        for (var stage : stages) {
            if (!ran.contains(stage.name())) notRun.add(stage.name());
        }
        var lines = new ArrayList<String>();
        lines.add("Protium test picture, frame " + frame);
        lines.add(ran.size() + " LIVE, " + notRun.size() + " NOT RUN");
        for (int i = 0; i < notRun.size(); i += 6)
            lines.add((i == 0 ? "NOT RUN: " : "  ") + String.join(", ", notRun.subList(i, Math.min(notRun.size(), i + 6))));
        return List.copyOf(lines);
    }

    /** A played native image is recorded and will cover everything the game's world graph could draw this frame. */
    public static boolean replacesWorld() { return RenderMode.CURRENT == RenderMode.PLAY && offered != null; }

    /** Called before {@code render3dHud}: the world is drawn and the HUD has yet to compose. */
    public static void beforeHud() {
        if (offered == null) return;
        if (!presented) copyToScreen();
        offered = null;
    }

    /** The parts of a prepared frame that the game draws itself. */
    public interface DebugShapes {
        boolean unifiedRenderer$any();
        /** Those the world hides, or those over everything. */
        void unifiedRenderer$draw(com.mojang.blaze3d.pipeline.RenderTarget screen, boolean onTop);
    }

    /** Hitboxes, chunk borders and other debug shapes: the game draws them over the native image, against its depth. */
    public static void drawDebugShapes(net.minecraft.client.renderer.feature.FeatureRenderDispatcher.PreparedFrame prepared) {
        var shapes = (DebugShapes) (Object) prepared;
        if (!shapes.unifiedRenderer$any()) return;
        copyToScreen();
        var screen = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        offered.presentDepth((VulkanGpuTexture) screen.getDepthTexture());
        VanillaWorldDraws.overlay(true);
        try {
            shapes.unifiedRenderer$draw(screen, false);
            shapes.unifiedRenderer$draw(screen, true);
        } finally {
            VanillaWorldDraws.overlay(false);
        }
    }

    private static void copyToScreen() {
        RenderSystem.assertOnRenderThread();
        var targets = offered;
        var destination = (VulkanGpuTexture) Minecraft.getInstance().gameRenderer.mainRenderTarget().getColorTexture();
        var copy = targets.present(destination, TEST_IMAGE ? testPattern(destination) : null);
        if (PROOF) {
            var receipt = new LinkedHashMap<String, Object>(copy);
            receipt.put("frame", offeredFrame);
            receipt.put("destination", NativeOverworldFullscreen.id(destination));
            receipt.put("format", destination.getFormat().name());
            receipt.put("width", destination.getWidth(0));
            receipt.put("height", destination.getHeight(0));
            receipts.add(receipt);
            readBack(destination, "presented");
        }
        shown = targets;
        presented = true;
    }

    /** After vanilla blended its entity outline over the presented image, before the GUI. */
    public static void afterOutline() {
        FrameCheck.afterWorld(shown);
        if (!presented) return;
        var screen = Minecraft.getInstance().gameRenderer.mainRenderTarget();
        if (PROOF) readBack((VulkanGpuTexture) screen.getColorTexture(), "outlined");
        if (OutputColorSpace.CURRENT == OutputColorSpace.SRGB) return;
        shown.convert((com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView) screen.getColorTextureView(), OutputColorSpace.CURRENT);
        if (PROOF) readBack((VulkanGpuTexture) screen.getColorTexture(), "converted");
    }

    /** The vanilla first-person hand is drawn by the pack on presented frames. */
    public static boolean presentedThisFrame() { return presented; }

    /** Lines for the test overlay. The GUI extracts before the world renders, so they describe the preceding frame. */
    public static List<String> overlay() { return presented ? statusLines : List.of(); }

    static boolean proofsPending() { return pendingReadbacks != 0; }

    /** Writes completed readbacks as {@code persistent-<boundary>-<frame>.bin} (game rows, RGBA8) and returns the receipts. */
    static Map<String, Object> writeProof(Path root) {
        if (pendingReadbacks != 0) throw new IllegalStateException("Presentation readbacks are still in flight");
        var files = new ArrayList<Map<String, Object>>();
        for (var readback : readbacks) {
            var file = "persistent-" + readback.boundary() + "-" + readback.frame() + ".bin";
            try (var mapped = readback.buffer().map(true, false)) {
                var data = mapped.data();
                byte[] bytes = new byte[data.remaining()];
                data.get(bytes);
                Files.write(root.resolve(file), bytes);
                files.add(Map.of("frame", readback.frame(), "file", file, "sha256", dev.unifiedrenderer.shader.runtime.PackPrepareProgram.hash(bytes)));
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            readback.buffer().close();
        }
        readbacks.clear();
        return Map.of("enabled", true, "testImage", TEST_IMAGE, "presented", List.copyOf(receipts), "readbacks", files);
    }

    private static void readBack(VulkanGpuTexture source, String boundary) {
        long bytes = (long) source.getWidth(0) * source.getHeight(0) * source.getFormat().blockSize();
        var buffer = RenderSystem.getDevice().createBuffer(() -> "Unified world color readback",
                GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST, bytes);
        readbacks.add(new Readback(offeredFrame, boundary, buffer));
        pendingReadbacks++;
        Gpu.copy(RenderSystem.getDevice().createCommandEncoder(), source, buffer, 0, () -> pendingReadbacks--, 0);
    }

    /**
     * Every texel distinct and every 8-bit value present, with y counted from the top of the image, whose last row comes first:
     * R = x mod 256, G = y mod 256, B = 16 * (x / 256) + y / 256, A = 255.
     */
    static ByteBuffer testPattern(VulkanGpuTexture destination) {
        int width = destination.getWidth(0), height = destination.getHeight(0);
        if (pattern == null || pattern.capacity() != width * height * 4) {
            pattern = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN);
            for (int y = height - 1; y >= 0; y--)
                for (int x = 0; x < width; x++)
                    pattern.put((byte) x).put((byte) y).put((byte) (16 * (x >> 8) + (y >> 8))).put((byte) 255);
            pattern.flip();
        }
        return pattern.duplicate();
    }
}
