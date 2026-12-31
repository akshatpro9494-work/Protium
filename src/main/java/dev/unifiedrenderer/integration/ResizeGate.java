package dev.unifiedrenderer.integration;

/** Lets a window size through once it has stayed the same for a few frames, so dragging an edge rebuilds only once. */
final class ResizeGate {
    static final int FRAMES = 3;
    static final long NANOS = 100_000_000L;
    private int width, height, frames;
    private long since;

    /** Call once per world frame. */
    boolean settled(int width, int height, long now) {
        if (this.width != width || this.height != height) {
            this.width = width;
            this.height = height;
            frames = 0;
            since = now;
        }
        if (frames < FRAMES) frames++;
        return frames >= FRAMES && now - since >= NANOS;
    }
}
