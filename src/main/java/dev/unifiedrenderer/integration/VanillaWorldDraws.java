package dev.unifiedrenderer.integration;

import java.util.Map;

/** Counts the draws the game's own world graph records, so a run can show that native frames contain none. */
public final class VanillaWorldDraws {
    private static boolean recording, outlined, overlaying;
    private static int draws;
    private static long nativeFrames, nativeFrameDraws, outlinedFrames, outlineDraws, vanillaFrames, vanillaDraws, overlayDraws;

    private VanillaWorldDraws() {}

    public static void begin(boolean entityOutline) {
        recording = true;
        outlined = entityOutline;
        draws = 0;
    }

    /** Called for every game draw; only those inside the world graph count. */
    public static void draw() {
        if (overlaying) overlayDraws++;
        else if (recording) draws++;
    }

    /** Debug shapes over a finished native image. */
    static void overlay(boolean active) { overlaying = active; }
    public static boolean overlaying() { return overlaying; }

    public static void end() {
        recording = false;
        if (!NativePresentation.replacesWorld()) { vanillaFrames++; vanillaDraws += draws; }
        else if (outlined) { outlinedFrames++; outlineDraws += draws; }
        else { nativeFrames++; nativeFrameDraws += draws; }
    }

    public static Map<String, Object> report() {
        return Map.of("nativeFrames", nativeFrames, "drawsInNativeFrames", nativeFrameDraws,
                "nativeFramesWithEntityOutline", outlinedFrames, "entityOutlineDraws", outlineDraws, "debugShapeDraws", overlayDraws,
                "vanillaFrames", vanillaFrames, "drawsInVanillaFrames", vanillaDraws);
    }
}
