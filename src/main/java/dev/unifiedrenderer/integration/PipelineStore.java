package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.settings.Places;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineCacheCreateInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.zip.CRC32C;

import static org.lwjgl.vulkan.VK10.*;

/**
 * What the driver has compiled, kept for the next start of the game. The driver has a store of its own but does not always
 * use it, and then a start compiles for 13 to 17 seconds.
 *
 * <p>One file in the game folder, written when the game ends. The driver ignores data of another card or driver version; a
 * checksum keeps damaged data away from it. {@code -Dunifiedrenderer.pipelineStore} names another file, or {@code off}.
 */
public final class PipelineStore {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    private static final String FILE = System.getProperty("unifiedrenderer.pipelineStore", "");
    private static final boolean ENABLED = RenderMode.CURRENT == RenderMode.PLAY && !FILE.equals("off");
    private static final long MAGIC = 0x3150_4950_5255L; // "URPIP1"
    private static final int HEADER = 16;
    /** Old packs and settings leave their pipelines behind; past this size the store starts again. */
    private static final long LARGEST = 256L << 20;

    private static long cache;
    private static boolean opened;
    // How long pipelines took, for the log.
    private static int made, slow;
    private static long nanos, longest;

    private PipelineStore() {}

    /** For {@code vkCreate*Pipelines}, from any thread; may be null. */
    public static synchronized long handle(VkDevice device) {
        if (!ENABLED || opened) return cache;
        opened = true;
        ByteBuffer data = null;
        try (var stack = MemoryStack.stackPush()) {
            data = read(file());
            var handle = stack.mallocLong(1);
            int result = vkCreatePipelineCache(device, VkPipelineCacheCreateInfo.calloc(stack).sType$Default().pInitialData(data), null, handle);
            if (result == VK_SUCCESS) cache = handle.get(0);
            LOGGER.info("Stored pipelines: {} MB{}", data == null ? 0 : data.remaining() >> 20, cache == 0 ? ", not usable" : "");
        } finally {
            MemoryUtil.memFree(data);
        }
        return cache;
    }

    public static synchronized void took(long time) {
        made++;
        nanos += time;
        longest = Math.max(longest, time);
        if (time > 50_000_000) slow++;
    }

    static synchronized String statistics() {
        return made + " in " + nanos / 1_000_000 + " ms, " + slow + " of them over 50 ms, longest " + longest / 1_000_000 + " ms";
    }

    /** Before the device goes and after the last pipeline was made. */
    static synchronized void close(VkDevice device) {
        if (cache == 0) return;
        ByteBuffer data = null;
        try (var stack = MemoryStack.stackPush()) {
            var size = stack.mallocPointer(1);
            if (vkGetPipelineCacheData(device, cache, size, null) == VK_SUCCESS && size.get(0) > 0 && size.get(0) <= LARGEST) {
                data = MemoryUtil.memAlloc((int) size.get(0));
                if (vkGetPipelineCacheData(device, cache, size, data) == VK_SUCCESS) write(file(), data.limit((int) size.get(0)));
            }
        } catch (IOException failure) {
            LOGGER.warn("The compiled pipelines could not be stored; the next start takes longer", failure);
        } finally {
            MemoryUtil.memFree(data);
            vkDestroyPipelineCache(device, cache, null);
            cache = 0;
        }
    }

    private static Path file() {
        return FILE.isEmpty() ? Places.folder().resolve("pipelines.bin") : Path.of(FILE);
    }

    /** @return null without a whole file; the caller frees the memory */
    static ByteBuffer read(Path file) {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) <= HEADER || Files.size(file) > LARGEST + HEADER) return null;
            byte[] bytes = Files.readAllBytes(file);
            var header = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            if (header.getLong() != MAGIC || header.getLong() != checksum(ByteBuffer.wrap(bytes, HEADER, bytes.length - HEADER))) return null;
            return MemoryUtil.memAlloc(bytes.length - HEADER).put(bytes, HEADER, bytes.length - HEADER).flip();
        } catch (IOException failure) {
            LOGGER.warn("The stored pipelines could not be read", failure);
            return null;
        }
    }

    /** Whole or not at all: a game that is ended meanwhile leaves the old file. */
    static void write(Path file, ByteBuffer data) throws IOException {
        Files.createDirectories(file.toAbsolutePath().getParent());
        var part = file.resolveSibling(file.getFileName() + ".part");
        try (var out = Files.newByteChannel(part, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
                java.nio.file.StandardOpenOption.WRITE)) {
            var header = ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN).putLong(MAGIC).putLong(checksum(data.duplicate())).flip();
            while (header.hasRemaining()) out.write(header);
            var rest = data.duplicate();
            while (rest.hasRemaining()) out.write(rest);
        }
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
    }

    private static long checksum(ByteBuffer data) {
        var sum = new CRC32C();
        sum.update(data);
        return sum.getValue();
    }
}
