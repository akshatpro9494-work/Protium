package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.SharedSectionMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Light data keeps its contents and its rules; only its copies, one per light update, share what did not change. */
@Mixin(value = DataLayerStorageMap.class, remap = false)
abstract class LightSectionMapMixin {
    @Shadow @Final @Mutable protected Long2ObjectOpenHashMap<DataLayer> map;

    @Inject(method = "<init>", at = @At("RETURN"), require = 1)
    private void unifiedRenderer$shareCopies(Long2ObjectOpenHashMap<DataLayer> given, CallbackInfo callback) {
        if (RenderMode.CURRENT.rendersNatively()) map = SharedSectionMap.of(given);
    }
}
