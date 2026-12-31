package dev.unifiedrenderer.integration.features.minimap;

import dev.unifiedrenderer.game.Textures;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.joml.Vector4f;
import org.slf4j.LoggerFactory;

import java.util.Arrays;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The map around the player as one texture of fixed size, with a pixel for each block. It wraps around: a chunk always has the
 * same place in it, and one that comes into reach takes the place of one that is far away on the other side. Chunks are
 * colored on a thread of their own, and only when they come or change.
 */
final class MapPictures implements AutoCloseable {
    static final int SIDE = 1024;
    private static final int CHUNKS = SIDE / 16, PER_FRAME = 12;
    private static final long NOBODY = Long.MIN_VALUE;

    /** @param open whether it has to be painted again, since not all of its blocks were known */
    private record Picture(int world, int x, int z, int[] colors, boolean open) {}

    private final GpuTexture texture;
    private final GpuTextureView textureView;
    private final long[] owners = new long[CHUNKS * CHUNKS];
    private final LongOpenHashSet changed = new LongOpenHashSet(), incomplete = new LongOpenHashSet();
    private final ConcurrentLinkedQueue<Picture> finished = new ConcurrentLinkedQueue<>();
    private final ExecutorService painter = Executors.newSingleThreadExecutor(work -> Thread.ofPlatform().daemon().name("Protium map").priority(Thread.MIN_PRIORITY).unstarted(work));
    private final BlockLooks looks = new BlockLooks();
    private final NativeImage piece = new NativeImage(16, 16, false);
    private ClientLevel level;
    /** Pictures of another world, or from another height, come too late. */
    private int world, around = Integer.MAX_VALUE, centerX, centerZ, reach;

    MapPictures() {
        var device = RenderSystem.getDevice();
        texture = device.createTexture("Protium map", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_RENDER_ATTACHMENT, GpuFormat.RGBA8_UNORM, SIDE, SIDE, 1, 1);
        textureView = device.createTextureView(texture);
        Arrays.fill(owners, NOBODY);
    }

    @Override public void close() {
        painter.shutdownNow();
        piece.close();
        textureView.close();
        texture.close();
    }

    TextureSetup setup(boolean smooth) { return TextureSetup.singleTexture(textureView, RenderSystem.getSamplerCache().getRepeat(smooth ? FilterMode.LINEAR : FilterMode.NEAREST)); }

    /** @param around as for {@link ChunkPicture} */
    void show(Minecraft mc, ClientLevel level, int around, int chunkX, int chunkZ, int reach) {
        boolean renewed = looks.renewed(mc);
        if (level != this.level) {
            this.level = level;
            this.around = around;
            world++;
            finished.clear();
            changed.clear();
            incomplete.clear();
            Arrays.fill(owners, NOBODY);
            RenderSystem.getDevice().createCommandEncoder().clearColorTexture(texture, new Vector4f());
            centerX = Integer.MIN_VALUE;
        } else if (around != this.around || renewed) {
            // The old picture stays until the new one is there, chunk by chunk.
            this.around = around;
            world++;
            Arrays.fill(owners, NOBODY);
            centerX = Integer.MIN_VALUE;
        }
        if (chunkX == centerX && chunkZ == centerZ && reach == this.reach) return;
        centerX = chunkX;
        centerZ = chunkZ;
        this.reach = reach;
        // From the player outwards, so what is near comes first.
        for (int ring = 0; ring <= reach; ring++) for (int x = -ring; x <= ring; x++) for (int z = -ring; z <= ring; z += Math.abs(x) == ring ? 1 : 2 * ring) take(chunkX + x, chunkZ + z);
    }

    private static int place(int x, int z) { return Math.floorMod(z, CHUNKS) * CHUNKS + Math.floorMod(x, CHUNKS); }

    private void take(int x, int z) {
        int place = place(x, z);
        long chunk = ChunkPos.pack(x, z);
        if (owners[place] == chunk) return;
        owners[place] = chunk;
        paint(x, z, true);
    }

    private LevelChunk loaded(int x, int z) { return level.getChunkSource().getChunk(x, z, ChunkStatus.FULL, false); }

    /** @param clear whether the place must become empty when there is no such chunk */
    private void paint(int x, int z, boolean clear) {
        var chunk = loaded(x, z);
        if (chunk == null) {
            if (clear) finished.add(new Picture(world, x, z, null, false));
            return;
        }
        LevelChunk north = loaded(x, z - 1), west = loaded(x - 1, z), corner = loaded(x - 1, z - 1);
        int world = this.world;
        var painting = new ChunkPicture(level, looks, around);
        painter.execute(() -> {
            try {
                var colors = painting.paint(chunk, north, west, corner);
                finished.add(new Picture(world, x, z, colors, painting.open));
            }
            catch (RuntimeException changing) {
                // The game changed the chunk at this moment and will say so.
                LoggerFactory.getLogger("protium").debug("A chunk of the map changed while it was read", changing);
            }
        });
    }

    /** The chunk came or a block in it changed. */
    void changed(int x, int z) { if (level != null && Math.abs(x - centerX) <= reach + 1 && Math.abs(z - centerZ) <= reach + 1) changed.add(ChunkPos.pack(x, z)); }

    /** Now and then: paints what changed since the last time. The chunks to the south and east take their first slopes from this one. */
    void repaint() {
        if (changed.isEmpty() && incomplete.isEmpty()) return;
        var again = new LongOpenHashSet(changed);
        again.addAll(incomplete);
        incomplete.clear();
        for (long chunk : changed) {
            again.add(ChunkPos.pack(ChunkPos.getX(chunk), ChunkPos.getZ(chunk) + 1));
            again.add(ChunkPos.pack(ChunkPos.getX(chunk) + 1, ChunkPos.getZ(chunk)));
            again.add(ChunkPos.pack(ChunkPos.getX(chunk) + 1, ChunkPos.getZ(chunk) + 1));
        }
        changed.clear();
        for (long chunk : again) {
            int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
            if (owners[place(x, z)] == chunk) paint(x, z, false);
        }
    }

    /** Brings finished chunks to the graphics card, a few in each frame. */
    void upload() {
        looks.answer();
        for (int count = 0; count < PER_FRAME; ) {
            var picture = finished.poll();
            if (picture == null) return;
            if (picture.world != world || owners[place(picture.x, picture.z)] != ChunkPos.pack(picture.x, picture.z)) continue;
            for (int i = 0; i < 256; i++) piece.setPixel(i & 15, i >> 4, picture.colors == null ? 0 : picture.colors[i]);
            Textures.write(RenderSystem.getDevice().createCommandEncoder(), texture, piece, Math.floorMod(picture.x, CHUNKS) * 16, Math.floorMod(picture.z, CHUNKS) * 16);
            if (picture.open) incomplete.add(ChunkPos.pack(picture.x, picture.z));
            count++;
        }
    }
}
