package dev.unifiedrenderer.integration.scene;

/**
 * Where terrain beyond the game's own sections lies. It is built like a section of 16 blocks, but each block can stand for
 * {@code scale} by {@code scale} real ones, with its real height. Such a section is wider than the packed positions reach, so it
 * is cut into parts of {@code blocks} by {@code blocks} combined blocks, which become meshes of their own.
 *
 * @param sectionX of the first real block of the part
 * @param turn     0 or 1, another one each time the same terrain is built, because both versions are in memory for a while
 */
public record FarPlacement(int scale, int blocks, int partX, int partZ, int sectionX, int sectionY, int sectionZ, int turn) {
    /** The packed positions reach from -8 to 24, and the small ones of the look without shaders end a step before that. */
    private static final float LOWEST = -8, HIGHEST = 23.9995f;

    /** How far the middle of the packed positions lies behind the corner of the first section, so that two sections fit. */
    public int shift() { return scale == 1 ? 0 : 8; }

    /** Which part holds a face in the middle of these places in the section. */
    public boolean holds(float x, float z) { return scale == 1 || part(x) == partX && part(z) == partZ; }
    private int part(float at) { return Math.clamp((int) (at / blocks), 0, 16 / blocks - 1); }

    /** Tells it from all other terrain at the same place. */
    public int kind() { return scale * 2 + turn; }

    boolean holds(int blockX, int blockZ) { return scale == 1 || (blockX & 15) / blocks == partX && (blockZ & 15) / blocks == partZ; }

    public float x(float inSection) { return scale == 1 ? inSection : Math.clamp((inSection - partX * blocks) * scale - 8, LOWEST, HIGHEST); }
    public float z(float inSection) { return scale == 1 ? inSection : Math.clamp((inSection - partZ * blocks) * scale - 8, LOWEST, HIGHEST); }
    float beforeX(float placed) { return scale == 1 ? placed : (placed + 8) / scale + partX * blocks; }
    float beforeZ(float placed) { return scale == 1 ? placed : (placed + 8) / scale + partZ * blocks; }
}
