package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.resources.SharedGeometryArena;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The step after the computer's memory: a file with terrain that nothing can show soon. Loading a section takes about 0.15 ms,
 * building it again 4.5 ms. Two threads read and write; the render thread only asks whether they are done.
 * The file belongs to one run of the game and goes with it. It is never a save or a cache for later.
 */
final class TerrainStorage implements AutoCloseable {
    static final boolean ENABLED = Offload.ENABLED && dev.unifiedrenderer.settings.Setting.OFFLOAD_STORAGE.on();
    private static final long FILE_BYTES = 4096L << 20, KEEP_FREE = 8192L << 20;

    /** Vertices in the file, one range after the other. */
    static final class Copy {
        private final SharedGeometryArena.Allocation place;
        private volatile boolean busy, failed;

        private Copy(SharedGeometryArena.Allocation place) { this.place = place; }

        /** Only then may anything that is copied go away. */
        boolean finished() { return !busy; }
        boolean failed() { return failed; }
        long bytes() { return place.size(); }
    }

    private interface Transfer { int at(ByteBuffer data, long position) throws IOException; }

    private final SharedGeometryArena places = new SharedGeometryArena(FILE_BYTES);
    private final FileChannel file;
    private final ExecutorService threads = Executors.newFixedThreadPool(2, work -> {
        var thread = new Thread(work, "Protium storage");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        return thread;
    });

    private TerrainStorage(FileChannel file) { this.file = file; }

    /** Null when there is no place for the file. */
    static TerrainStorage open(Path folder) {
        try {
            Files.createDirectories(folder);
            if (Files.getFileStore(folder).getUsableSpace() < FILE_BYTES + KEEP_FREE) return null;
            return new TerrainStorage(FileChannel.open(Files.createTempFile(folder, "terrain", ".tmp"),
                    StandardOpenOption.READ, StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE));
        } catch (IOException failure) {
            LoggerFactory.getLogger("protium").warn("No terrain goes to storage", failure);
            return null;
        }
    }

    /** Starts to write the ranges at {@code addresses}. Null when the file is full. */
    Copy write(long[] addresses, long[] bytes) {
        long all = 0;
        for (long part : bytes) all += part;
        var place = places.tryAllocate(all, 1).orElse(null);
        if (place == null) return null;
        var copy = new Copy(place);
        start(copy, addresses, bytes, file::write);
        return copy;
    }

    /** Starts to read all of {@code copy} into ranges of the sizes it was written with. */
    void read(Copy copy, long[] addresses, long[] bytes) { start(copy, addresses, bytes, file::read); }

    private void start(Copy copy, long[] addresses, long[] bytes, Transfer transfer) {
        copy.busy = true;
        threads.execute(() -> {
            try {
                long position = copy.place.offset();
                for (int i = 0; i < addresses.length; i++) {
                    var data = MemoryUtil.memByteBuffer(addresses[i], Math.toIntExact(bytes[i]));
                    while (data.hasRemaining()) {
                        int moved = transfer.at(data, position);
                        if (moved < 0) throw new IOException("The terrain file ends early");
                        position += moved;
                    }
                }
            } catch (Throwable failure) {
                LoggerFactory.getLogger("protium").warn("Terrain could not be moved to or from storage", failure);
                copy.failed = true;
            } finally {
                copy.busy = false;
            }
        });
    }

    /** Forgets a finished copy. */
    void drop(Copy copy) { places.retire(copy.place, 0); }

    long bytes() { return places.accounting().liveBytes(); }

    /** Waits for what is under way: it reads and writes memory that goes next. */
    @Override public void close() {
        threads.shutdown();
        try {
            if (!threads.awaitTermination(30, TimeUnit.SECONDS)) throw new IllegalStateException("The storage does not answer");
            file.close();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException failure) {
            LoggerFactory.getLogger("protium").warn("The terrain file did not close", failure);
        }
    }
}
