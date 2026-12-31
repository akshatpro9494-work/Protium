package dev.unifiedrenderer.server.mixin.creatures;

import dev.unifiedrenderer.server.BoxedSection;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps its box in the {@link BoxedSection} up to date. This is the only place in which the game changes it. */
@Mixin(value = Entity.class, remap = false)
abstract class EntityMixin implements BoxedSection.Member {
    @Unique private BoxedSection unifiedRenderer$section;
    @Unique private int unifiedRenderer$place;

    @Override public void unifiedRenderer$join(BoxedSection section, int place) {
        unifiedRenderer$section = section;
        unifiedRenderer$place = place;
    }

    @Override public int unifiedRenderer$place(BoxedSection section) { return unifiedRenderer$section == section ? unifiedRenderer$place : -1; }

    @Inject(method = "setBoundingBox", at = @At("RETURN"))
    private void unifiedRenderer$moved(AABB box, CallbackInfo info) {
        if (unifiedRenderer$section != null) unifiedRenderer$section.unifiedRenderer$moved(unifiedRenderer$place, box);
    }
}
