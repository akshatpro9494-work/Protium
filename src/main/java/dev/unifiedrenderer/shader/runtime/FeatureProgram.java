package dev.unifiedrenderer.shader.runtime;

/** The pack programs that draw models, items, text and other submitted geometry. */
public enum FeatureProgram {
    TERRAIN("gbuffers_terrain"),
    BLOCK("gbuffers_block"),
    BLOCK_TRANSLUCENT("gbuffers_block_translucent"),
    ENTITIES("gbuffers_entities"),
    ENTITIES_GLINT("gbuffers_entities", true),
    ENTITIES_TRANSLUCENT("gbuffers_entities_translucent"),
    ENTITIES_TRANSLUCENT_GLINT("gbuffers_entities_translucent", true),
    HAND("gbuffers_hand"),
    HAND_GLINT("gbuffers_hand", true),
    HAND_WATER("gbuffers_hand_water"),
    HAND_WATER_GLINT("gbuffers_hand_water", true),
    /** The glint as a layer of its own, as the game draws it before 26.3. */
    ARMOR_GLINT("gbuffers_armor_glint"),
    BEACON("gbuffers_beaconbeam"),
    EYES("gbuffers_spidereyes"),
    LIGHTNING("gbuffers_lightning"),
    DAMAGE("gbuffers_damagedblock"),
    BASIC("gbuffers_basic"),
    LINE("gbuffers_line");

    private final String source;
    private final boolean glint;

    FeatureProgram(String source) { this(source, false); }
    FeatureProgram(String source, boolean glint) {
        this.source = source;
        this.glint = glint;
    }

    /** File name of the program without its folder and extension. */
    public String source() { return source; }
    /** Whether the program adds the enchantment glint itself (Iris's IRIS_INLINE_GLINT). */
    public boolean glint() { return glint; }
    public boolean entity() { return source.startsWith("gbuffers_entities"); }
    public boolean hand() { return source.startsWith("gbuffers_hand"); }
    /** The program a hand uses when Iris draws it in the translucent pass. */
    public FeatureProgram translucentHand() { return this == HAND ? HAND_WATER : this == HAND_GLINT ? HAND_WATER_GLINT : this; }
}
