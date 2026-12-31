package dev.unifiedrenderer.server;

import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.function.Predicate;

/**
 * Reads many blocks of one section. The game goes through five objects for each block; three of them are the same for the whole section and are
 * looked up once. Only for questions that change nothing: a new kind of block can give the section another storage.
 */
public final class SectionReader {
    /** Where a section keeps its blocks. The class of the game is hidden. */
    public interface Data {
        BitStorage unifiedRenderer$storage();
        Palette<?> unifiedRenderer$palette();
    }

    private static final VarHandle DATA;

    static {
        try {
            DATA = MethodHandles.privateLookupIn(PalettedContainer.class, MethodHandles.lookup()).findVarHandle(PalettedContainer.class, "data", Class.forName(PalettedContainer.class.getName() + "$Data"));
        } catch (ReflectiveOperationException changed) {
            throw new ExceptionInInitializerError(changed);
        }
    }

    private BitStorage storage;
    private Palette<?> palette;

    public void open(LevelChunkSection section) {
        var data = (Data) (Object) DATA.getVolatile(section.getStates());
        storage = data.unifiedRenderer$storage();
        palette = data.unifiedRenderer$palette();
    }

    /** One bit for each place, 64 in each number, in the order x, z, y: whether its block is one of these. Each kind of block is asked about once. */
    public long[] where(Predicate<BlockState> wanted) {
        var found = new long[64];
        var ids = new int[4096];
        storage.unpack(ids);
        var answers = new byte[256];
        for (int place = 0; place < ids.length; place++) {
            int id = ids[place];
            int answer = id < answers.length ? answers[id] : 0;
            if (answer == 0) {
                answer = wanted.test((BlockState) palette.valueFor(id)) ? 2 : 1;
                if (id < answers.length) answers[id] = (byte) answer;
            }
            if (answer == 2) found[place >> 6] |= 1L << place;
        }
        return found;
    }

    public BlockState at(int x, int y, int z) {
        int place = (y & 15) << 8 | (z & 15) << 4 | x & 15, id = storage instanceof SimpleBitStorage bits ? bits.get(place) : storage.get(place);
        // Java can follow a call only up to two kinds, so those of ordinary terrain are named.
        if (palette instanceof HashMapPalette<?> many) return (BlockState) many.valueFor(id);
        return (BlockState) (palette instanceof LinearPalette<?> few ? few.valueFor(id) : palette.valueFor(id));
    }
}
