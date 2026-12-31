package dev.unifiedrenderer.integration;

import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongObjectBiConsumer;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongSets;
import it.unimi.dsi.fastutil.objects.ObjectCollection;
import it.unimi.dsi.fastutil.objects.ObjectCollections;
import net.minecraft.core.SectionPos;

import java.util.Arrays;
import java.util.Map;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongFunction;

/**
 * A map from sections to values whose copies share everything that did not change since. The game copies its map of light
 * data at every light update; at 32 chunks that is several megabytes each time, in arrays so large that they fill the Java
 * heap between two collections.
 *
 * <p>The sections lie in tiles of 4x4 columns. A copy takes over the tiles of the original, and whoever writes to a shared
 * tile first makes one of its own. So a tile that two maps know never changes again, and other threads may read a copy as
 * safely as one made by the game. Like the original, one map has a single writer.
 */
public final class SharedSectionMap<V> extends Long2ObjectOpenHashMap<V> {
    private static final int SIDE_BITS = 5, SIDE = 1 << SIDE_BITS, TILES = SIDE * SIDE;

    /** Null where no section is. */
    private final Tile<V>[] tiles;
    /** The tiles that only this map knows. */
    private final long[] own = new long[TILES / Long.SIZE];
    private int count;

    private static final class Tile<V> extends Long2ObjectOpenHashMap<V> {}

    @SuppressWarnings("unchecked")
    private SharedSectionMap(Tile<V>[] tiles, int count) {
        super(0);
        this.tiles = tiles == null ? new Tile[TILES] : tiles;
        this.count = count;
    }

    /** @return {@code map} itself when it is shared already, otherwise a shared map with its contents */
    public static <V> SharedSectionMap<V> of(Long2ObjectOpenHashMap<V> map) {
        if (map instanceof SharedSectionMap<V> shared) return shared;
        var result = new SharedSectionMap<V>(null, 0);
        for (var entry : map.long2ObjectEntrySet()) result.put(entry.getLongKey(), entry.getValue());
        return result;
    }

    private static int tile(long section) {
        return SectionPos.x(section) >> 2 & SIDE - 1 | (SectionPos.z(section) >> 2 & SIDE - 1) << SIDE_BITS;
    }

    /** The tile at {@code index}, ready to be written. */
    private Tile<V> writable(int index) {
        var tile = tiles[index];
        long bit = 1L << index;
        if (tile != null && (own[index >> 6] & bit) != 0) return tile;
        own[index >> 6] |= bit;
        return tiles[index] = tile == null ? new Tile<>() : (Tile<V>) tile.clone();
    }

    private <R> R change(long section, Function<Tile<V>, R> action) {
        int index = tile(section);
        var tile = writable(index);
        int before = tile.size();
        var result = action.apply(tile);
        count += tile.size() - before;
        if (tile.isEmpty()) tiles[index] = null;
        return result;
    }

    @Override public V get(long section) {
        var tile = tiles[tile(section)];
        return tile == null ? null : tile.get(section);
    }

    @Override public boolean containsKey(long section) {
        var tile = tiles[tile(section)];
        return tile != null && tile.containsKey(section);
    }

    @Override public V put(long section, V value) {
        return change(section, tile -> tile.put(section, value));
    }

    @Override public V remove(long section) {
        return containsKey(section) ? change(section, tile -> tile.remove(section)) : null;
    }

    @Override public SharedSectionMap<V> clone() {
        Arrays.fill(own, 0);
        return new SharedSectionMap<>(tiles.clone(), count);
    }

    @Override public int size() { return count; }
    @Override public boolean isEmpty() { return count == 0; }
    @Override public void clear() { Arrays.fill(tiles, null); count = 0; }

    // The game does none of what follows. Another mod may: it gets the right answer, and sets of entries only to read.

    @Override public V getOrDefault(long section, V other) { return containsKey(section) ? get(section) : other; }
    @Override public V putIfAbsent(long section, V value) { return change(section, tile -> tile.putIfAbsent(section, value)); }
    @Override public boolean remove(long section, Object value) { return change(section, tile -> tile.remove(section, value)); }
    @Override public boolean replace(long section, V old, V value) { return change(section, tile -> tile.replace(section, old, value)); }
    @Override public V replace(long section, V value) { return change(section, tile -> tile.replace(section, value)); }
    @Override public V computeIfAbsent(long section, LongFunction<? extends V> maker) { return change(section, tile -> tile.computeIfAbsent(section, maker)); }
    @Override public V computeIfAbsent(long section, Long2ObjectFunction<? extends V> maker) { return change(section, tile -> tile.computeIfAbsent(section, maker)); }
    @Override public V computeIfPresent(long section, BiFunction<? super Long, ? super V, ? extends V> maker) { return change(section, tile -> tile.computeIfPresent(section, maker)); }
    @Override public V compute(long section, BiFunction<? super Long, ? super V, ? extends V> maker) { return change(section, tile -> tile.compute(section, maker)); }
    @Override public V merge(long section, V value, BiFunction<? super V, ? super V, ? extends V> maker) { return change(section, tile -> tile.merge(section, value, maker)); }
    @Override public void putAll(Map<? extends Long, ? extends V> map) { map.forEach((section, value) -> put(section.longValue(), value)); }
    @Override public void forEach(LongObjectBiConsumer<? super V> action) { for (var tile : tiles) if (tile != null) tile.forEach(action); }

    private Long2ObjectOpenHashMap<V> plain() {
        var result = new Long2ObjectOpenHashMap<V>(count);
        forEach((LongObjectBiConsumer<V>) result::put);
        return result;
    }

    @Override public FastEntrySet<V> long2ObjectEntrySet() { return plain().long2ObjectEntrySet(); }
    @Override public LongSet keySet() { return LongSets.unmodifiable(plain().keySet()); }
    @Override public ObjectCollection<V> values() { return ObjectCollections.unmodifiable(plain().values()); }
    @Override public boolean containsValue(Object value) { return plain().containsValue(value); }
    @Override public int hashCode() { return plain().hashCode(); }
    @Override public boolean trim() { return true; }
    @Override public boolean trim(int size) { return true; }
    @Override public void ensureCapacity(int capacity) {}
}
