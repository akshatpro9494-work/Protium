package dev.unifiedrenderer.integration;

/** What the game's search for visible sections has to be told, and counts for the test reports. */
public final class VisibleSections {
    /** Changed sections that the search would have missed. */
    public static long passedOn;
    /** Searches repeated because terrain had come since the last one. */
    public static long repeated;

    /** Terrain came since the last search that started with everything built. Set by the threads that build sections. */
    private static volatile boolean grown;
    private static volatile long grownAt;
    private static long repeatedAt;

    private VisibleSections() {}

    /** A chunk arrived or a section was built for the first time. */
    public static void grow() {
        grownAt = System.nanoTime();
        grown = true;
    }

    /** Whether everything built so far was there when the last search began. */
    public static boolean complete() { return !grown; }

    /** True when the search is due again: once new terrain is quiet, and every few seconds where it never is. */
    public static boolean repeat(boolean nothingWaits) {
        if (!grown || !nothingWaits) return false;
        long now = System.nanoTime();
        if (now - repeatedAt < (now - grownAt < 250_000_000L ? 5_000_000_000L : 1_000_000_000L)) return false;
        grown = false;
        repeatedAt = now;
        repeated++;
        return true;
    }
}
