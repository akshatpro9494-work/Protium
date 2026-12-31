package dev.unifiedrenderer.settings;

/** The tabs of the settings screen, in their order. */
public enum Page {
    SHADERS("Shaders", "Shader pack and its options."),
    RENDERER("Renderer", "How the world is drawn. Most of it counts after a restart."),
    WORLD("World", "What of the world is shown: blocks, weather, sky, fog, particles and moving textures."),
    PLAY("Quality of life", "Small helpers while playing."),
    PERFORMANCE("Performance", "Speed and sensors on the screen, and a benchmark."),
    INTERFACE("Interface", "Crosshair, bars and the look of the screens.");

    public final String label, explanation;

    Page(String label, String explanation) {
        this.label = label;
        this.explanation = explanation;
    }
}
