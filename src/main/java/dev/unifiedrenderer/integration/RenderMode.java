package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.settings.Setting;

import java.util.Locale;

/** What the native renderer does in this process. */
public enum RenderMode {
    /** Vanilla only. */
    OFF,
    /** A fixed number of native frames with readbacks and receipts, then an orderly retirement. */
    CAPTURE,
    /** Native frames without any readback, query or evidence file. */
    PLAY;

    /** The launch argument decides where it is set. A run that names a recorded plan to check against captures. Otherwise the player's settings count. */
    public static final RenderMode CURRENT = parse(System.getProperty("unifiedrenderer.renderMode"),
            System.getProperty("unifiedrenderer.persistentOverworldPlan") != null, Setting.RENDERER.on());

    static RenderMode parse(String requested, boolean witnessed, boolean chosen) {
        if (requested == null) return witnessed ? CAPTURE : chosen ? PLAY : OFF;
        return valueOf(requested.toUpperCase(Locale.ROOT));
    }

    public boolean rendersNatively() { return this != OFF; }

    /** An optional part of the renderer: the property decides where it is set, otherwise a played frame includes it. */
    public static boolean feature(String property) {
        String value = System.getProperty(property);
        return value == null ? CURRENT == PLAY : Boolean.parseBoolean(value);
    }
}
