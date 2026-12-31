package dev.unifiedrenderer.integration;

/**
 * Decides, for one game frame, whether the native renderer may draw it, and how much of the renderer outlives a frame it
 * may not draw. Knows nothing about the game, so every transition can be tested as a plain value.
 */
final class LiveTransitions {
    /** What stays on the GPU while the game draws its own world. */
    enum Keep {
        /** A gap of a few frames; the pack's history goes on afterwards. */
        ALL,
        /** The window is changing: shadow maps, light and terrain stay, everything window-sized goes. */
        WORLD,
        NOTHING
    }

    /** The facts one frame is judged by. */
    record State(boolean reloading, boolean worldOpen, String recovering, boolean improvedTransparency,
                 boolean terrainFits, boolean programsReady, boolean screenFits, boolean screenSettled, String screenRefused,
                 boolean previousCamera) {
        /** Everything as it is on an ordinary frame. */
        static final State ORDINARY = new State(false, true, null, false, true, true, true, true, null, true);
    }

    record Vanilla(String reason, Keep keep) {}

    private LiveTransitions() {}

    /** Null when the frame can be native. The first obstacle that lets go of the most decides. */
    static Vanilla decide(State state) {
        if (state.reloading()) return gone("Resources are reloading");
        if (!state.worldOpen()) return gone("No world is open");
        if (state.recovering() != null) return gone(state.recovering());
        if (state.improvedTransparency()) return gone("Improved Transparency is on; the shader pack needs it off");
        if (!state.terrainFits()) return gone("The terrain does not fit into the video memory; a lower render distance or smaller resource packs help");
        if (!state.programsReady()) return gone("Compiling the shader pack");
        if (!state.screenFits()) {
            if (state.screenRefused() != null) return new Vanilla(state.screenRefused(), Keep.WORLD);
            if (!state.screenSettled()) return new Vanilla("The window size is changing", Keep.WORLD);
        }
        if (!state.previousCamera()) return new Vanilla("Waiting for a preceding frame", Keep.ALL);
        return null;
    }

    private static Vanilla gone(String reason) { return new Vanilla(reason, Keep.NOTHING); }
}
