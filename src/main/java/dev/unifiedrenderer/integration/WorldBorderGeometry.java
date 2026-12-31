package dev.unifiedrenderer.integration;

/**
 * The vanilla world border mesh as its renderer last uploaded it: POSITION_TEX quads, one per horizontal direction
 * in {@code Direction.get2DDataValue()} order, relative to the border origin.
 */
public interface WorldBorderGeometry {
    /** The last uploaded vertex bytes, or null before the first rebuild. */
    byte[] unifiedRenderer$borderVertices();
    double unifiedRenderer$originX();
    double unifiedRenderer$originZ();
}
