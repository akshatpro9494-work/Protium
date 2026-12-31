package dev.unifiedrenderer.server.mixin.hoppers;

import dev.unifiedrenderer.server.Nearby;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = EntitySectionStorage.class, remap = false)
abstract class EntitySectionStorageMixin implements Nearby.Storage {
    @Unique private int unifiedRenderer$changes;

    @Override public int unifiedRenderer$changes() { return unifiedRenderer$changes; }

    @Inject(method = "createSection", at = @At("HEAD"))
    private void unifiedRenderer$added(long place, CallbackInfoReturnable<EntitySection<?>> info) { unifiedRenderer$changes++; }

    @Inject(method = "remove", at = @At("HEAD"))
    private void unifiedRenderer$removed(long place, CallbackInfo info) { unifiedRenderer$changes++; }
}
