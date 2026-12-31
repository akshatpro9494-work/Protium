package dev.unifiedrenderer.server.mixin.hoppers;

import dev.unifiedrenderer.server.Nearby;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = ServerLevel.class, remap = false)
abstract class ServerLevelMixin implements Nearby.World {
    @Shadow @Final private PersistentEntitySectionManager<Entity> entityManager;

    @Override public EntitySectionStorage<?> unifiedRenderer$storage() { return ((SectionManagerAccess) entityManager).unifiedRenderer$sections(); }
}
