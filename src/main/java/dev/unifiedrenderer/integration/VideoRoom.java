package dev.unifiedrenderer.integration;

/** The part of {@link VideoMemory} that other packages ask. */
public final class VideoRoom {
    /** What distant terrain leaves on the card for the terrain around the player. */
    static final long FAR_KEEPS_FREE = 768L << 20;

    private VideoRoom() {}

    public static boolean forFarTerrain(long bytes) { return VideoMemory.fits(bytes + FAR_KEEPS_FREE); }

    /** Which kind of distant terrain suits the card. The player decides. */
    public static String suggestion() {
        if (!VideoMemory.known()) return "";
        return VideoMemory.read().budgetBytes() >= 14L << 30 ? " Your graphics card has enough memory for both." : " For the memory of your graphics card, simpler terrain is the better choice.";
    }
}
