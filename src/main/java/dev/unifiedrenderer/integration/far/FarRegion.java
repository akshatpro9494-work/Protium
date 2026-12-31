package dev.unifiedrenderer.integration.far;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCopy;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ColorResolver;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * What the game's section builder sees of saved chunks: 16 blocks to each side, of which each may stand for several real ones
 * beside each other, and some around them. One object serves a thread, section after section.
 *
 * <p>Places that no sky light reaches are filled. Nobody sees them from far away, and their walls would be most of the terrain.
 *
 * <p>What lies beside combined blocks may be drawn in another kind, by the game or not at all yet. Each side leaves out faces
 * that the other hides, so at the edges real blocks decide: see {@link #edge}.
 */
final class FarRegion extends RenderSectionRegion {
    private static final int AROUND = 2, SIZE = 16 + 2 * AROUND, UNKNOWN = -1;
    /** Tints of the area: 3 by 3 samples, four blocks apart, as smooth as the game's own at its usual setting. */
    private static final int TINT_STEP = 4;

    interface Chunks { SavedChunk at(int chunkX, int chunkZ); }

    private final ClientLevel level;
    private final BiomeManager biomes;
    private final boolean sky;
    private final BlockState[] states = new BlockState[SIZE * SIZE * SIZE];
    private final short[] lights = new short[SIZE * SIZE * SIZE];
    private final Map<ColorResolver, int[]> tints = new IdentityHashMap<>();
    private final BlockState[] kinds = new BlockState[16];
    private final int[] counts = new int[16];
    private Chunks chunks;
    /** In combined blocks and as the builder asks; the first real block of combined block 0. */
    private int left, bottom, back, realX, realZ, scale, blend;

    FarRegion(ClientLevel level, long biomeSeed) {
        super(level, 0, 0, 0, new SectionCopy[27]);
        this.level = level;
        sky = level.dimensionType().hasSkyLight();
        biomes = new BiomeManager((x, y, z) -> chunks.at(x >> 2, z >> 2).biome(x << 2, y << 2, z << 2), biomeSeed);
    }

    /** @param sectionX of the section that is built, as the builder calls it */
    void begin(Chunks chunks, int scale, int sectionX, int sectionY, int sectionZ, int realX, int realZ, int blend) {
        this.chunks = chunks;
        this.scale = scale;
        this.realX = realX;
        this.realZ = realZ;
        this.blend = blend;
        left = (sectionX << 4) - AROUND;
        bottom = (sectionY << 4) - AROUND;
        back = (sectionZ << 4) - AROUND;
        Arrays.fill(states, null);
        Arrays.fill(lights, (short) UNKNOWN);
        tints.values().forEach(colors -> Arrays.fill(colors, 0));
    }

    /** Whether anything of the section can be seen. */
    boolean visible() {
        if (!sky) return true;
        for (int y = 1; y < SIZE - 1; y++) for (int z = 1; z < SIZE - 1; z++) for (int x = 1; x < SIZE - 1; x++) if (light(x, y, z) >> 4 != 0) return true;
        return false;
    }

    private int index(int x, int y, int z) {
        if ((x | y | z) < 0 || x >= SIZE || y >= SIZE || z >= SIZE) return -1;
        return (y * SIZE + z) * SIZE + x;
    }

    private int light(int x, int y, int z) {
        int at = index(x, y, z);
        if (at < 0) return 0;
        int known = lights[at];
        return known != UNKNOWN ? known : (lights[at] = (short) findLight(realX(x), bottom + y, realZ(z)));
    }

    private int realX(int x) { return realX + (x - AROUND) * scale; }
    private int realZ(int z) { return realZ + (z - AROUND) * scale; }

    /** The brightest of what is combined: the others are inside of something. */
    private int findLight(int x, int y, int z) {
        int skyLight = 0, lamps = 0;
        for (int dx = 0; dx < scale; dx++) for (int dz = 0; dz < scale; dz++) {
            int light = chunks.at(x + dx >> 4, z + dz >> 4).light(x + dx, y, z + dz);
            skyLight = Math.max(skyLight, light >> 4);
            lamps = Math.max(lamps, light & 15);
        }
        return skyLight << 4 | lamps;
    }

    private BlockState state(int x, int y, int z) {
        int at = index(x, y, z);
        if (at < 0) return FarBlocks.DARK;
        var known = states[at];
        if (known != null) return known;
        var found = scale == 1 ? single(realX(x), bottom + y, realZ(z)) : edge(x, y, z, combined(realX(x), bottom + y, realZ(z)));
        if (sky && (found.isAir() || scale > 1 && !found.isSolidRender()) && light(x, y, z) >> 4 == 0) found = FarBlocks.DARK;
        return states[at] = found;
    }

    private BlockState single(int x, int y, int z) {
        var chunk = chunks.at(x >> 4, z >> 4);
        // The end of what is loaded gets no wall, on either side.
        if (chunk == SavedChunk.MISSING) return x >= realX && z >= realZ && x < realX + 16 * scale && z < realZ + 16 * scale ? FarBlocks.AIR : FarBlocks.DARK;
        return chunk.block(x, y, z);
    }

    /**
     * Closes the gaps to a neighbour of another kind. A combined block at the edge is solid if one of the real blocks that touch
     * the edge is, because the neighbour leaves out its face there. One beyond the edge hides a face only if all that touch it do.
     */
    private BlockState edge(int x, int y, int z, BlockState found) {
        int last = AROUND + 15;
        if (x == AROUND) found = touching(realX(x), y, realZ(z), 0, 1, true, found);
        if (x == last) found = touching(realX(x) + scale - 1, y, realZ(z), 0, 1, true, found);
        if (z == AROUND) found = touching(realX(x), y, realZ(z), 1, 0, true, found);
        if (z == last) found = touching(realX(x), y, realZ(z) + scale - 1, 1, 0, true, found);
        if (x == AROUND - 1) return touching(realX(x) + scale - 1, y, realZ(z), 0, 1, false, found);
        if (x == last + 1) return touching(realX(x), y, realZ(z), 0, 1, false, found);
        if (z == AROUND - 1) return touching(realX(x), y, realZ(z) + scale - 1, 1, 0, false, found);
        if (z == last + 1) return touching(realX(x), y, realZ(z), 1, 0, false, found);
        return found;
    }

    /** @return a block of the row that is solid, or beyond the edge one that is not; air before water, which hides the water beside it */
    private BlockState touching(int x, int y, int z, int stepX, int stepZ, boolean solid, BlockState found) {
        if (solid && found.isSolidRender()) return found;
        BlockState open = null, closed = null;
        for (int i = 0; i < scale; i++) {
            var state = FarBlocks.combined(single(x + i * stepX, bottom + y, z + i * stepZ));
            if (state.isSolidRender()) closed = state;
            else if (open != FarBlocks.AIR) open = state;
        }
        if (solid) return closed != null ? closed : found;
        return open != null ? open : closed;
    }

    /** What most of the blocks are, if at least half of them are something. */
    private BlockState combined(int x, int y, int z) {
        int kindCount = 0, solid = 0;
        for (int dx = 0; dx < scale; dx++) for (int dz = 0; dz < scale; dz++) {
            var state = single(x + dx, y, z + dz);
            state = FarBlocks.combined(state);
            if (state == FarBlocks.AIR) continue;
            solid++;
            int kind = 0;
            while (kind < kindCount && kinds[kind] != state) kind++;
            if (kind == kindCount) {
                kinds[kindCount++] = state;
                counts[kind] = 0;
            }
            counts[kind]++;
        }
        if (solid * 2 < scale * scale) return FarBlocks.AIR;
        int most = 0;
        for (int kind = 1; kind < kindCount; kind++) if (counts[kind] > counts[most]) most = kind;
        return kinds[most];
    }

    @Override public BlockState getBlockState(BlockPos position) { return state(position.getX() - left, position.getY() - bottom, position.getZ() - back); }
    @Override public FluidState getFluidState(BlockPos position) { return getBlockState(position).getFluidState(); }
    @Override public BlockEntity getBlockEntity(BlockPos position) { return null; }

    @Override public int getBrightness(LightLayer layer, BlockPos position) {
        int light = light(position.getX() - left, position.getY() - bottom, position.getZ() - back);
        return layer == LightLayer.SKY ? light >> 4 : light & 15;
    }

    @Override public int getRawBrightness(BlockPos position, int darker) {
        return Math.max(getBrightness(LightLayer.BLOCK, position), getBrightness(LightLayer.SKY, position) - darker);
    }

    @Override public int getBlockTint(BlockPos position, ColorResolver resolver) {
        int x = Math.clamp(position.getX() - left, 0, SIZE - 1), y = Math.clamp(position.getY() - bottom, 0, SIZE - 1), z = Math.clamp(position.getZ() - back, 0, SIZE - 1);
        var known = tints.computeIfAbsent(resolver, unused -> new int[SIZE * SIZE * SIZE]);
        int at = index(x, y, z);
        // Every tint is opaque, so 0 means that it is not known yet.
        return known[at] != 0 ? known[at] : (known[at] = tint(resolver, realX(x) + scale / 2, bottom + y, realZ(z) + scale / 2) | 0xff000000);
    }

    private int tint(ColorResolver resolver, int x, int y, int z) {
        int red = 0, green = 0, blue = 0, count = 0, reach = scale == 1 ? blend : blend == 0 ? 0 : 1, step = scale == 1 ? 1 : TINT_STEP;
        var at = new BlockPos.MutableBlockPos();
        for (int dz = -reach; dz <= reach; dz++) for (int dx = -reach; dx <= reach; dx++) {
            int bx = x + dx * step, bz = z + dz * step;
            var biome = biome(at, bx, y, bz);
            if (biome == null) continue;
            int color = resolver.getColor(biome, bx, bz);
            red += color >> 16 & 255;
            green += color >> 8 & 255;
            blue += color & 255;
            count++;
        }
        return count == 0 ? -1 : red / count << 16 | green / count << 8 | blue / count;
    }

    private Biome biome(BlockPos.MutableBlockPos at, int x, int y, int z) {
        if (chunks.at(x >> 4, z >> 4) == SavedChunk.MISSING) return null;
        var found = scale == 1 ? biomes.getBiome(at.set(x, y, z)) : chunks.at(x >> 4, z >> 4).biome(x, y, z);
        return found == null ? null : found.value();
    }
}
