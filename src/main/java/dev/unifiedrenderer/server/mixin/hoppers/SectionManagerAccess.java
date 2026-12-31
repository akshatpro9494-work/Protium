package dev.unifiedrenderer.server.mixin.hoppers;

import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = PersistentEntitySectionManager.class, remap = false)
interface SectionManagerAccess {
    @Accessor("sectionStorage") EntitySectionStorage<?> unifiedRenderer$sections();
}
