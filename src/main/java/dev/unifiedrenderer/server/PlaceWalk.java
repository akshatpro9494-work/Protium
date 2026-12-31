package dev.unifiedrenderer.server;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.LevelHeightAccessor;

import java.util.Collections;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Beds, workplaces and meeting points in a square, in the order of the game: chunk by chunk along x and then z, from the lowest section up, kind by kind.
 * Goes on only as far as somebody takes from it, because a chunk that was not needed before is loaded on the way.
 */
public final class PlaceWalk extends Spliterators.AbstractSpliterator<PoiRecord> {
    /** What the walk needs from the game's storage. */
    public interface Storage extends SectionColumns<Object> {
        LevelHeightAccessor unifiedRenderer$heights();
        /** As the game asks: loads the chunk where that has not happened. */
        Object unifiedRenderer$load(int chunkX, int sectionY, int chunkZ);
    }

    public interface Section { Map<Holder<PoiType>, Set<PoiRecord>> unifiedRenderer$byType(); }

    private final Storage storage;
    private final Predicate<Holder<PoiType>> kind;
    private final Predicate<? super PoiRecord> state;
    private final BlockPos center;
    private final int range, minX, maxX, maxZ, minY, sections;
    private int x, z, section;
    private boolean entered;
    private long rest;
    private Iterator<Map.Entry<Holder<PoiType>, Set<PoiRecord>>> kinds = Collections.emptyIterator();
    private Iterator<PoiRecord> records = Collections.emptyIterator();

    public PlaceWalk(Storage storage, Predicate<Holder<PoiType>> kind, Predicate<? super PoiRecord> state, BlockPos center, int range) {
        super(Long.MAX_VALUE, Spliterator.ORDERED | Spliterator.NONNULL);
        this.storage = storage;
        this.kind = kind;
        this.state = state;
        this.center = center;
        this.range = range;
        int chunks = Math.floorDiv(range, 16) + 1, chunkX = SectionPos.blockToSectionCoord(center.getX()), chunkZ = SectionPos.blockToSectionCoord(center.getZ());
        x = minX = chunkX - chunks;
        maxX = chunkX + chunks;
        z = chunkZ - chunks;
        maxZ = chunkZ + chunks;
        minY = storage.unifiedRenderer$heights().getMinSectionY();
        sections = storage.unifiedRenderer$heights().getSectionsCount();
    }

    @Override public boolean tryAdvance(Consumer<? super PoiRecord> taker) {
        while (true) {
            while (records.hasNext()) {
                var record = records.next();
                if (!state.test(record) || Math.abs(record.getPos().getX() - center.getX()) > range || Math.abs(record.getPos().getZ() - center.getZ()) > range) continue;
                taker.accept(record);
                return true;
            }
            if (kinds.hasNext()) {
                var next = kinds.next();
                if (kind.test(next.getKey())) records = next.getValue().iterator();
            } else if (!nextSection()) return false;
        }
    }

    private boolean nextSection() {
        for (; z <= maxZ; z++, x = minX) for (; x <= maxX; x++, entered = false) {
            if (!entered) {
                entered = true;
                section = 0;
                rest = storage.unifiedRenderer$sections(x, z);
            }
            while (section < sections) {
                Object found;
                if (rest == SectionColumns.UNKNOWN) found = storage.unifiedRenderer$load(x, minY + section++, z);
                else {
                    long above = rest & -1L << section;
                    if (above == 0) break;
                    section = Long.numberOfTrailingZeros(above) + 1;
                    found = storage.unifiedRenderer$section(x, minY + section - 1, z);
                }
                if (!(found instanceof Section places)) continue;
                kinds = places.unifiedRenderer$byType().entrySet().iterator();
                return true;
            }
        }
        return false;
    }
}
