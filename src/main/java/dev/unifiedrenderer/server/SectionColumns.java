package dev.unifiedrenderer.server;

/** For each loaded chunk the sections that have beds, workplaces or meeting points at all. A search over 49 chunks looks at a few sections instead of 1,176. */
public interface SectionColumns<R> {
    /** Not loaded yet: the game has to be asked for each section, which loads them. */
    long UNKNOWN = -1;

    /** One bit for each section from the lowest one, or {@link #UNKNOWN}. */
    long unifiedRenderer$sections(int chunkX, int chunkZ);

    R unifiedRenderer$section(int chunkX, int sectionY, int chunkZ);
}
