package dev.unifiedrenderer.server;

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.phys.AABB;

import java.util.Arrays;

/** The sections in which the game would look for creatures in a box that stays where it is. Looked up again only when a section comes or goes somewhere. */
public final class Nearby {
    /** Counts how often a section was added or removed. */
    public interface Storage { int unifiedRenderer$changes(); }

    public interface World { EntitySectionStorage<?> unifiedRenderer$storage(); }

    private final AABB box;
    private EntitySectionStorage<?> storage;
    private EntitySection<?>[] sections;
    private int changes;

    public Nearby(AABB box) { this.box = box; }

    /** False only if no creature at all is in the box. */
    public boolean maybeAny(EntitySectionStorage<?> now) {
        if (storage != now || changes != ((Storage) now).unifiedRenderer$changes()) find(now);
        for (var section : sections) if (section instanceof BoxedSection boxed ? boxed.unifiedRenderer$any(box) : !section.isEmpty()) return true;
        return false;
    }

    private void find(EntitySectionStorage<?> now) {
        storage = now;
        changes = ((Storage) now).unifiedRenderer$changes();
        // Creatures count for the section of their feet; the game looks this much further for those that reach into the box.
        int minX = SectionPos.posToSectionCoord(box.minX - 2), minY = SectionPos.posToSectionCoord(box.minY - 4), minZ = SectionPos.posToSectionCoord(box.minZ - 2);
        int maxX = SectionPos.posToSectionCoord(box.maxX + 2), maxY = SectionPos.posToSectionCoord(box.maxY), maxZ = SectionPos.posToSectionCoord(box.maxZ + 2);
        var found = new EntitySection<?>[(maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1)];
        int count = 0;
        for (int x = minX; x <= maxX; x++) for (int y = minY; y <= maxY; y++) for (int z = minZ; z <= maxZ; z++) {
            var section = now.getSection(SectionPos.asLong(x, y, z));
            if (section != null) found[count++] = section;
        }
        sections = Arrays.copyOf(found, count);
    }
}
