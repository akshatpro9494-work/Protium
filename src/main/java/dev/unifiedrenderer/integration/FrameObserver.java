package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferImageCopy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.*;

/**
 * The renderer's only outlet for evidence: image and buffer readbacks, compiled modules and report notes.
 *
 * <p>{@link #none()} turns every call into a no-op, so passes state what is worth observing without knowing the render
 * mode, and a played frame allocates no readback memory and writes no file.
 */
final class FrameObserver implements AutoCloseable {
    private static final boolean MATCHED_CAMERA = Boolean.getBoolean("unifiedrenderer.matchedCameraCapture");

    /** For runs that only compare the shown image: every other readback costs gigabytes of host memory. */
    private static final boolean FINAL_IMAGE_ONLY = Boolean.getBoolean("unifiedrenderer.finalImageOnly");
    /** Names of the images between passes to keep, as a pattern; all when unset. A full set can exceed the video memory. */
    private static final java.util.regex.Pattern BOUNDARIES = java.util.Optional.ofNullable(System.getProperty("unifiedrenderer.keepBoundaries"))
            .map(java.util.regex.Pattern::compile).orElse(null);

    private record Readback(long sequence, String file, String image, int level, int width, int height, VulkanGpuBuffer buffer) {}

    private final Path root;
    private final Map<String, Object> report;
    private final int frames;
    private final VulkanCommandEncoder encoder;
    private final Set<String> modules = new HashSet<>();
    private final ArrayDeque<Readback> pending = new ArrayDeque<>();
    private final List<Map<String, Object>> completed = new ArrayList<>();
    // VulkanGpuBuffer.close() defers destruction on the game encoder. Allocating
    // another full set every frame can exhaust commit before reclamation.
    final DiagnosticReadbacks<VulkanGpuBuffer> buffers = new DiagnosticReadbacks<>(
            bytes -> (VulkanGpuBuffer) RenderSystem.getDevice().createBuffer(
                    () -> "Overworld diagnostic " + bytes, GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, bytes),
            VulkanGpuBuffer::close);

    /** Content hash for receipts; empty in a played frame. */
    String hash(byte[] bytes) { return root == null ? "" : dev.unifiedrenderer.shader.runtime.PackPrepareProgram.hash(bytes); }

    private FrameObserver(Path root, Map<String, Object> report, int frames) {
        this.root = root;
        this.report = report;
        this.frames = frames;
        encoder = root == null ? null : RendererDiagnostics.borrowedVulkanDevice().createCommandEncoder();
    }

    static FrameObserver none() { return new FrameObserver(null, Map.of(), 0); }

    /** Observes exactly {@code frames} frames into {@code root}; notes go to {@code report}. */
    static FrameObserver capture(Path root, Map<String, Object> report, int frames) {
        if (frames <= 0) throw new IllegalArgumentException("A capture needs at least one frame");
        return new FrameObserver(java.util.Objects.requireNonNull(root), report, frames);
    }

    boolean enabled() { return root != null; }
    /** Whether the images between passes are read back too. */
    boolean intermediates() { return enabled() && !FINAL_IMAGE_ONLY; }
    private boolean wanted(String boundary) { return intermediates() && (BOUNDARIES == null || BOUNDARIES.matcher(boundary).find()); }
    boolean matchedCamera() { return enabled() && MATCHED_CAMERA; }
    int frames() { return frames; }
    /** The evidence directory, or null when nothing is observed. */
    Path root() { return root; }

    void note(String key, Object value) { if (enabled()) report.put(key, value); }

    /** Writes a compiled module once as {@code persistent-<name>.spv}. */
    void module(String name, byte[] spirv) throws IOException {
        if (enabled() && modules.add(name))
            Files.write(root.resolve("persistent-" + name + ".spv"), spirv, StandardOpenOption.CREATE_NEW);
    }

    void image(long sequence, VulkanGpuTexture image, int level, String boundary) {
        if (!wanted(boundary)) return;
        int width = NativeColorMips.extent(image.getWidth(0), level);
        int height = NativeColorMips.extent(image.getHeight(0), level);
        var buffer = buffers.acquire((long) width * height * image.getFormat().blockSize());
        pending.add(new Readback(sequence, file(sequence, boundary, level), NativeOverworldFullscreen.id(image), level, width, height, buffer));
        if (level == 0) {
            Gpu.copy(RenderSystem.getDevice().createCommandEncoder(), image, buffer, 0, () -> {}, 0);
            return;
        }
        // The game texture reports a shifted extent of zero on the short axis of the last mip.
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            var copy = VkBufferImageCopy.calloc(1, stack);
            copy.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(level).layerCount(1);
            copy.get(0).imageExtent().set(width, height, 1);
            vkCmdCopyImageToBuffer(commands, image.vkImage(), VK_IMAGE_LAYOUT_GENERAL, buffer.vkBuffer(), copy);
            GraphicsPipelines.hostBarrier(commands, buffer);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not read history mip");
            encoder.execute(commands);
        }
    }

    void buffer(long sequence, VulkanGpuBuffer source, String boundary) {
        if (!wanted(boundary)) return;
        var buffer = buffers.acquire(source.size());
        pending.add(new Readback(sequence, file(sequence, boundary, 0), Long.toUnsignedString(source.vkBuffer(), 16),
                0, Math.toIntExact(source.size()), 1, buffer));
        RenderSystem.getDevice().createCommandEncoder().copyToBuffer(source.slice(), buffer.slice());
    }

    void volume(long sequence, NativeStorageImages owner, NativeStorageImages.Image image, NativeStorageImages.Box box, String boundary) {
        if (!wanted(boundary)) return;
        var buffer = buffers.acquire(box.bytes(image.spec().format()));
        pending.add(new Readback(sequence, file(sequence, boundary, 0), Long.toUnsignedString(image.imageHandle(), 16),
                0, box.width(), box.height() * box.depth(), buffer));
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try {
            owner.copyRegionToBuffer(commands, image, box, buffer.vkBuffer(), 0, buffer.size());
            owner.prepareGraphics(commands, image, VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
            GraphicsPipelines.hostBarrier(commands, buffer);
            owner.append(commands);
        } catch (RuntimeException | LinkageError | AssertionError failure) {
            owner.abortRecording();
            throw failure;
        }
    }

    private static String file(long sequence, String boundary, int level) {
        return "persistent-history-" + sequence + "-" + boundary + "-" + level + ".bin";
    }

    /** Exports the readbacks of every frame up to {@code completedSequence}, whose fence has signalled. */
    void drain(long completedSequence) throws IOException {
        while (!pending.isEmpty() && pending.getFirst().sequence() <= completedSequence) {
            var read = pending.getFirst();
            String hash = export(read.buffer(), read.file());
            completed.add(Map.of("file", read.file(), "bytes", read.buffer().size(), "sha256", hash,
                    "image", read.image(), "level", read.level(), "width", read.width(), "height", read.height()));
            buffers.exported(read.buffer());
            pending.removeFirst();
        }
    }

    List<Map<String, Object>> finish() throws IOException {
        drain(Long.MAX_VALUE);
        return List.copyOf(completed);
    }

    // Both consumers use the same host copy so mapped GPU memory is read only once.
    private ByteBuffer chunk;

    String export(VulkanGpuBuffer buffer, String file) throws IOException { return export(buffer, file, 0); }

    /** @param row bytes of one image row to write the last row first, or 0 to keep the order */
    String export(VulkanGpuBuffer buffer, String file, int row) throws IOException {
        try (var mapping = buffer.map(true, false);
             var channel = FileChannel.open(root.resolve(file), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            var data = mapping.data();
            var digest = MessageDigest.getInstance("SHA-256");
            if (chunk == null) chunk = ByteBuffer.allocate(1 << 20);
            for (int left = data.remaining(); left > 0;) {
                int count = row == 0 ? Math.min(chunk.capacity(), left) : row;
                left -= count;
                data.get(row == 0 ? data.capacity() - left - count : left, chunk.array(), 0, count);
                digest.update(chunk.array(), 0, count);
                chunk.clear().limit(count);
                while (chunk.hasRemaining()) channel.write(chunk);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    @Override public void close() {
        buffers.close();
        pending.clear();
    }
}
