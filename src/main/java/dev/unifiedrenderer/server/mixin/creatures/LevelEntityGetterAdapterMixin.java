package dev.unifiedrenderer.server.mixin.creatures;

import dev.unifiedrenderer.server.Solid;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.LevelEntityGetterAdapter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = LevelEntityGetterAdapter.class, remap = false)
abstract class LevelEntityGetterAdapterMixin implements Solid.Sections {
    @Shadow @Final private EntitySectionStorage<?> sectionStorage;

    @Override public EntitySectionStorage<?> unifiedRenderer$sections() { return sectionStorage; }
}
