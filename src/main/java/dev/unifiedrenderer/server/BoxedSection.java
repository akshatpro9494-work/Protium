package dev.unifiedrenderer.server;

import net.minecraft.world.phys.AABB;

/**
 * The boxes of all creatures of a section, side by side in memory. A search for neighbours goes through them without a look at the creatures
 * themselves. A creature knows its place and tells every change of its box.
 */
public interface BoxedSection {
    interface Member {
        void unifiedRenderer$join(BoxedSection section, int place);
        /** Its place, or -1 where it belongs to another section. */
        int unifiedRenderer$place(BoxedSection section);
    }

    void unifiedRenderer$moved(int place, AABB box);

    /** False only if no creature of the section is in the box. */
    boolean unifiedRenderer$any(AABB box);
}
