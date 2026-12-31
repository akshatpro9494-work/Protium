package dev.unifiedrenderer.integration.far;

import com.mojang.blaze3d.vertex.VertexSorting;
import dev.unifiedrenderer.integration.far.FarArea.Built;
import dev.unifiedrenderer.integration.far.FarArea.Tile;
import dev.unifiedrenderer.integration.plain.PlainFar;
import dev.unifiedrenderer.integration.scene.FarPlacement;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.BiomeManager;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Builds distant terrain on threads of its own, which give way to all others. */
final class FarBuilder {
    /** A third of the processor. */
    static final int THREADS = Math.clamp(Runtime.getRuntime().availableProcessors() / 3, 1, 8);
    private static final int AROUND = 1, SIDE = FarArea.CHUNKS + 2 * AROUND;
    /** Water is seen from above. */
    private static final VertexSorting FROM_ABOVE = VertexSorting.byDistance(8, 1000, 8);
    private static ExecutorService workers;
    private static final ThreadLocal<SectionBufferBuilderPack> BUFFERS = ThreadLocal.withInitial(SectionBufferBuilderPack::new);

    private final ClientLevel level;
    private final SectionCompiler compiler;
    private final FarChunks chunks;
    private final boolean shaded;
    private final int blend;
    private final long biomeSeed;
    /** Those that no thread uses now. Not kept by the threads, which outlive the world. */
    private final Queue<FarRegion> regions = new ConcurrentLinkedQueue<>();
    private final Queue<Built> done = new ConcurrentLinkedQueue<>();
    private volatile boolean closed, failed;

    FarBuilder(ClientLevel level, ServerLevel server, SectionCompiler compiler, boolean shaded, int blend) {
        this.level = level;
        this.compiler = compiler;
        this.shaded = shaded;
        this.blend = blend;
        biomeSeed = BiomeManager.obfuscateSeed(server.getSeed());
        chunks = new FarChunks(server, workers());
    }

    private static synchronized ExecutorService workers() {
        if (workers == null) workers = Executors.newFixedThreadPool(THREADS, task -> {
            var thread = new Thread(task, "Distant terrain");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY + 1);
            return thread;
        });
        return workers;
    }

    Built next() { return done.poll(); }

    void changed(long chunk) { chunks.forget(chunk); }

    void start(FarArea area, int scale) {
        long started = System.nanoTime();
        int turn = area.turn & 1, x = area.x * FarArea.CHUNKS, z = area.z * FarArea.CHUNKS;
        var around = new ArrayList<CompletableFuture<SavedChunk>>(SIDE * SIDE);
        for (int dz = 0; dz < SIDE; dz++) for (int dx = 0; dx < SIDE; dx++) around.add(chunks.chunk(x - AROUND + dx, z - AROUND + dz, true));
        CompletableFuture.allOf(around.toArray(CompletableFuture[]::new)).thenRunAsync(() -> {
            if (closed) return;
            var found = new SavedChunk[SIDE * SIDE];
            for (int i = 0; i < found.length; i++) found[i] = around.get(i).join();
            Built built;
            var free = regions.poll();
            var region = free == null ? new FarRegion(level, biomeSeed) : free;
            try {
                built = build(area, scale, turn, started, found, region);
                regions.add(region);
            } catch (RuntimeException | LinkageError wrong) {
                if (!failed) LoggerFactory.getLogger("protium").warn("Distant terrain at {} {} could not be built", x * 16, z * 16, wrong);
                failed = true;
                built = new Built(area, scale, started, List.of(List.of(), List.of(), List.of(), List.of()), 0, 0);
            }
            done.add(built);
            if (closed) drain();
        }, workers());
    }

    private Built build(FarArea area, int scale, int turn, long started, SavedChunk[] around, FarRegion region) {
        int left = area.x * FarArea.CHUNKS, back = area.z * FarArea.CHUNKS;
        FarRegion.Chunks chunks = (x, z) -> {
            int dx = x - left + AROUND, dz = z - back + AROUND;
            return dx < 0 || dz < 0 || dx >= SIDE || dz >= SIDE ? SavedChunk.MISSING : around[dz * SIDE + dx];
        };
        var groups = new ArrayList<List<Tile>>(4);
        for (int i = 0; i < 4; i++) groups.add(new ArrayList<>());
        int bottom = Integer.MAX_VALUE, top = Integer.MIN_VALUE;
        boolean sky = level.dimensionType().hasSkyLight();
        for (int x = 0; x < FarArea.CHUNKS; x += scale) for (int z = 0; z < FarArea.CHUNKS; z += scale) {
            for (int y = level.getMinSectionY(); y <= level.getMaxSectionY(); y++) {
                if (closed) return new Built(area, scale, started, groups, 0, 0);
                if (empty(chunks, left + x, y, back + z, scale, sky)) continue;
                region.begin(chunks, scale, left + x, y, back + z, left + x << 4, back + z << 4, blend);
                if (!region.visible()) continue;
                var parts = new ArrayList<FarPlacement>(4);
                int cut = Math.max(1, scale / 2);
                for (int part = 0; part < cut * cut; part++)
                    parts.add(new FarPlacement(scale, 16 / cut, part % cut, part / cut, left + x + part % cut * 2, y, back + z + part / cut * 2, turn));
                int before = groups.get(0).size() + groups.get(1).size() + groups.get(2).size() + groups.get(3).size();
                compile(region, SectionPos.of(left + x, y, back + z), parts, (part, tile) -> groups.get((part.sectionX() - left) / 2 + (part.sectionZ() - back) / 2 * 2).add(tile));
                if (groups.get(0).size() + groups.get(1).size() + groups.get(2).size() + groups.get(3).size() == before) continue;
                bottom = Math.min(bottom, y << 4);
                top = Math.max(top, (y << 4) + 16);
            }
        }
        return new Built(area, scale, started, groups, bottom, top);
    }

    /** Whether nothing of the section can be seen: only air in it, or no light from the sky in it and around it. */
    private static boolean empty(FarRegion.Chunks chunks, int x, int y, int z, int size, boolean sky) {
        boolean air = true, dark = sky;
        for (int dz = 0; dz < size; dz++) for (int dx = 0; dx < size; dx++) air &= chunks.at(x + dx, z + dz).onlyAir(y);
        if (air) return true;
        for (int dz = -1; dz <= size && dark; dz++) for (int dx = -1; dx <= size && dark; dx++) for (int dy = -1; dy <= 1; dy++) dark &= chunks.at(x + dx, z + dz).noSkyLight(y + dy);
        return dark;
    }

    private void compile(FarRegion region, SectionPos section, List<FarPlacement> parts, java.util.function.BiConsumer<FarPlacement, Tile> into) {
        var buffers = BUFFERS.get();
        try {
            if (shaded) {
                var meshes = SceneTerrainInputs.compileFar(compiler, section, region, FROM_ABOVE, buffers, parts);
                if (meshes == null) return;
                for (var mesh : meshes) {
                    if (mesh.shadowMesh().empty()) mesh.close();
                    else into.accept(mesh.placement(), new Tile(mesh, null));
                }
                return;
            }
            var results = compiler.compile(section, region, FROM_ABOVE, buffers);
            try {
                for (var part : parts) {
                    var tile = PlainFar.build(results, part);
                    if (tile != null) into.accept(part, new Tile(null, tile));
                }
            } finally { results.release(); }
        } finally { buffers.clearAll(); }
    }

    private void drain() { for (Built built; (built = done.poll()) != null; ) built.close(); }

    void close() {
        closed = true;
        chunks.close();
        drain();
    }

    /** Chunks from the save, from the server's memory, newly generated and failed. */
    String statistics() { return chunks.read + " chunks read, " + chunks.copied + " copied, " + chunks.generated + " generated, " + chunks.again + " asked again, " + chunks.failed + " failed"; }
}
