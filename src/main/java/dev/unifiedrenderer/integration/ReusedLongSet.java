package dev.unifiedrenderer.integration;

import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A copy of a set that keeps its table for the next copy. {@code clone()} makes a new table each time; from 16 chunks on that
 * is an array of a megabyte or more, and one of those is enough for Java to start a collection.
 */
public final class ReusedLongSet extends LongOpenHashSet {
    private static final VarHandle KEY;

    static {
        try {
            KEY = MethodHandles.privateLookupIn(LongOpenHashSet.class, MethodHandles.lookup()).findVarHandle(LongOpenHashSet.class, "key", long[].class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Makes this set equal to {@code source}. Nobody may still read the previous copy. */
    public ReusedLongSet copy(LongOpenHashSet source) {
        var table = (long[]) KEY.get(source);
        if (key.length != table.length) key = new long[table.length];
        System.arraycopy(table, 0, key, 0, table.length);
        n = table.length - 1; // The last place stands for zero.
        mask = n - 1;
        maxFill = HashCommon.maxFill(n, f);
        size = source.size();
        containsNull = source.contains(0L);
        return this;
    }
}
