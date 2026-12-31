package dev.unifiedrenderer.game;

import java.util.List;

/** What shader packs are told about the Iris release that players of this Minecraft version use. */
public final class PackContract {
    /** Iris release whose source contract is implemented, in its own macro notation. */
    public static final int IRIS_VERSION = 11205;
    /** Flags that not every release sets. */
    public static final List<String> FLAGS = List.of("IRIS_INLINE_GLINT");
    /** What Iris announces and this mod does not have: particles have no numbers of a pack here. */
    public static final List<String> LEFT_OUT = List.of("IRIS_PARTICLE_PROPERTIES_SUPPORT");

    private PackContract() {}
}
