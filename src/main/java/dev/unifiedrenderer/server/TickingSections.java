package dev.unifiedrenderer.server;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Where in a chunk blocks or fluids tick at random: one bit for each section, and one for each place of a section once it has been ticked. Three of
 * 4096 places are drawn in a tick and almost always nothing ticks there; that is known from half a kilobyte instead of from the blocks themselves.
 * Every section reports what changes in it.
 */
public final class TickingSections {
    /** A chunk of the server. Null where it has more sections than bits. */
    public interface Chunk { TickingSections unifiedRenderer$ticking(); }

    public interface Section { void unifiedRenderer$report(TickingSections to, int index); }

    /** Sections are looked through on the thread of the server only. */
    private static final SectionReader READER = new SectionReader();

    private long sections;
    private final long[][] places;

    public TickingSections(int sections) { places = new long[sections][]; }

    /** The first ticking section from this one on, or -1. */
    public int next(int from) {
        long rest = from < Long.SIZE ? sections & -1L << from : 0;
        return rest == 0 ? -1 : Long.numberOfTrailingZeros(rest);
    }

    /** The places of a section, 64 in each number, in the order x, z, y. */
    public long[] places(int index, LevelChunkSection section) {
        var known = places[index];
        if (known != null) return known;
        READER.open(section);
        return places[index] = READER.where(TickingSections::ticks);
    }

    /** All blocks of a section are new. */
    public void replaced(int index, boolean ticks) {
        places[index] = null;
        set(index, ticks);
    }

    public void changed(int index, boolean ticks, int x, int y, int z, BlockState state) {
        set(index, ticks);
        var known = places[index];
        if (known == null) return;
        int place = y << 8 | z << 4 | x;
        if (ticks(state)) known[place >> 6] |= 1L << place;
        else known[place >> 6] &= ~(1L << place);
    }

    private void set(int section, boolean ticks) {
        long bit = 1L << section;
        sections = ticks ? sections | bit : sections & ~bit;
    }

    private static boolean ticks(BlockState state) { return state.isRandomlyTicking() || state.getFluidState().isRandomlyTicking(); }
}
