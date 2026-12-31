package dev.unifiedrenderer.integration.far;

import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;

import java.util.function.IntFunction;

/** The blocks, biomes and light of a chunk as they were at one moment. Never changes, so any thread can read it. */
final class SavedChunk {
    /** A place in the world without anything saved, or that nobody asked for. */
    static final SavedChunk MISSING = new SavedChunk(0, 0);
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final DataLayer DARK = new DataLayer(0), BRIGHT = new DataLayer(15);

    private final int bottom;
    /** By section from the lowest one; null where there is only air. */
    private final PalettedContainer<BlockState>[] blocks;
    private final PalettedContainerRO<Holder<Biome>>[] biomes;
    private final DataLayer[] sky, lamps;

    @SuppressWarnings("unchecked")
    private SavedChunk(int bottom, int sections) {
        this.bottom = bottom;
        blocks = new PalettedContainer[sections];
        biomes = new PalettedContainerRO[sections];
        sky = new DataLayer[sections];
        lamps = new DataLayer[sections];
    }

    static SavedChunk of(ServerLevel level, SerializableChunkData data) {
        var chunk = new SavedChunk(level.getMinSectionY(), level.getSectionsCount());
        var above = new DataLayer[1];
        for (var part : data.sectionData()) {
            int at = part.y() - chunk.bottom;
            if (at == chunk.blocks.length) above[0] = part.skyLight();
            if (at < 0 || at >= chunk.blocks.length) continue;
            if (part.chunkSection() != null) chunk.blocks(at, part.chunkSection(), false);
            chunk.sky[at] = part.skyLight();
            chunk.lamps[at] = part.blockLight();
        }
        chunk.finishLight(level.dimensionType().hasSkyLight(), above[0]);
        return chunk;
    }

    /** Of a chunk that the server has. It may go on changing meanwhile; then it is read again later. */
    static SavedChunk of(ServerLevel level, ChunkAccess from) {
        var chunk = new SavedChunk(level.getMinSectionY(), level.getSectionsCount());
        var sections = from.getSections();
        var light = level.getLightEngine();
        IntFunction<SectionPos> place = y -> SectionPos.of(from.getPos(), y);
        for (int at = 0; at < chunk.blocks.length; at++) {
            chunk.blocks(at, sections[at], true);
            chunk.sky[at] = light.getLayerListener(LightLayer.SKY).getDataLayerData(place.apply(chunk.bottom + at));
            chunk.lamps[at] = light.getLayerListener(LightLayer.BLOCK).getDataLayerData(place.apply(chunk.bottom + at));
            if (chunk.sky[at] != null) chunk.sky[at] = chunk.sky[at].copy();
            if (chunk.lamps[at] != null) chunk.lamps[at] = chunk.lamps[at].copy();
        }
        chunk.finishLight(level.dimensionType().hasSkyLight(), light.getLayerListener(LightLayer.SKY).getDataLayerData(place.apply(chunk.bottom + chunk.blocks.length)));
        return chunk;
    }

    private void blocks(int at, LevelChunkSection section, boolean copy) {
        if (!section.hasOnlyAir()) blocks[at] = copy ? section.getStates().copy() : section.getStates();
        biomes[at] = section.getBiomes();
    }

    /** The game leaves out light that follows from what is above. */
    private void finishLight(boolean hasSky, DataLayer above) {
        for (int at = blocks.length - 1; at >= 0; at--) {
            if (lamps[at] == null) lamps[at] = DARK;
            if (!hasSky) sky[at] = DARK;
            else if (sky[at] == null) sky[at] = above == null ? BRIGHT : fromAbove(above);
            above = sky[at];
        }
    }

    private static DataLayer fromAbove(DataLayer above) {
        if (above == BRIGHT || above == DARK) return above;
        var below = new DataLayer();
        boolean bright = true, dark = true;
        for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) {
            int light = above.get(x, 0, z);
            bright &= light == 15;
            dark &= light == 0;
            for (int y = 0; y < 16; y++) below.set(x, y, z, light);
        }
        return bright ? BRIGHT : dark ? DARK : below;
    }

    private int section(int y) { return (y >> 4) - bottom; }

    BlockState block(int x, int y, int z) {
        int at = section(y);
        var here = at < 0 || at >= blocks.length ? null : blocks[at];
        return here == null ? AIR : here.get(x & 15, y & 15, z & 15);
    }

    /** Light of the sky in the upper four bits, light of blocks in the lower ones. */
    int light(int x, int y, int z) {
        int at = section(y);
        if (at >= blocks.length) return at == 0 ? 0 : 15 << 4;
        return at < 0 ? 0 : sky[at].get(x & 15, y & 15, z & 15) << 4 | lamps[at].get(x & 15, y & 15, z & 15);
    }

    /** Null outside of the world. All in blocks. */
    Holder<Biome> biome(int x, int y, int z) {
        if (blocks.length == 0) return null;
        return biomes[Math.clamp(section(y), 0, blocks.length - 1)].get(x >> 2 & 3, y >> 2 & 3, z >> 2 & 3);
    }

    boolean onlyAir(int sectionY) {
        int at = sectionY - bottom;
        return at < 0 || at >= blocks.length || blocks[at] == null;
    }

    boolean noSkyLight(int sectionY) {
        int at = sectionY - bottom;
        return at < 0 || at < blocks.length && (sky[at] == DARK || sky[at].isDefinitelyFilledWith(0));
    }
}
