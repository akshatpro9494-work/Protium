package dev.unifiedrenderer.server.mixin.creatures;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * For the few sections around a creature the game walks through all sections of the world with the same x. Here they are looked up directly, in the
 * order in which the game comes to them: that order decides who pushes whom first.
 */
@Mixin(value = EntitySectionStorage.class, remap = false)
abstract class EntitySectionStorageMixin<T extends EntityAccess> {
    /** Beyond this many sections the walk of the game is the shorter one. */
    @Unique private static final int unifiedRenderer$FEW = 64;

    @Shadow @Final private Long2ObjectMap<EntitySection<T>> sections;

    @Inject(method = "forEachAccessibleNonEmptySection", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$near(AABB box, AbortableIterationConsumer<EntitySection<T>> consumer, CallbackInfo info) {
        int minX = SectionPos.posToSectionCoord(box.minX - 2), minY = SectionPos.posToSectionCoord(box.minY - 4), minZ = SectionPos.posToSectionCoord(box.minZ - 2);
        int maxX = SectionPos.posToSectionCoord(box.maxX + 2), maxY = SectionPos.posToSectionCoord(box.maxY), maxZ = SectionPos.posToSectionCoord(box.maxZ + 2);
        if (maxX < minX || maxY < minY || maxZ < minZ || (long) (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1) > unifiedRenderer$FEW) return;
        info.cancel();
        for (int x = minX; x <= maxX; x++) {
            // The game sorts by the packed place, in which numbers below zero come after the others.
            for (int half = 0; half < 2; half++) for (int z = half == 0 ? Math.max(minZ, 0) : minZ, endZ = half == 0 ? maxZ : Math.min(maxZ, -1); z <= endZ; z++) {
                for (int part = 0; part < 2; part++) for (int y = part == 0 ? Math.max(minY, 0) : minY, endY = part == 0 ? maxY : Math.min(maxY, -1); y <= endY; y++) {
                    var section = sections.get(SectionPos.asLong(x, y, z));
                    if (section != null && !section.isEmpty() && section.getStatus().isAccessible() && consumer.accept(section).shouldAbort()) return;
                }
            }
        }
    }
}
