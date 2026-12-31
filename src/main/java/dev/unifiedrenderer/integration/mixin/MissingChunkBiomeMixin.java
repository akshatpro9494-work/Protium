package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Remembers the biome that a world gives for missing chunks. It is always the same one, but the game looks it up in the
 * registries for each of the many points a tint color blends, which cost the building threads up to a tenth of their time.
 */
@Mixin(value = ClientLevel.class, remap = false)
abstract class MissingChunkBiomeMixin {
    @Unique private volatile Holder<Biome> unifiedRenderer$missing;

    @Inject(method = "getUncachedBiome(III)Lnet/minecraft/core/Holder;", at = @At("HEAD"), cancellable = true, require = 1)
    private void unifiedRenderer$known(int x, int y, int z, CallbackInfoReturnable<Holder<Biome>> callback) {
        if (RenderMode.CURRENT.rendersNatively() && unifiedRenderer$missing != null) callback.setReturnValue(unifiedRenderer$missing);
    }

    @Inject(method = "getUncachedBiome(III)Lnet/minecraft/core/Holder;", at = @At("RETURN"), require = 1)
    private void unifiedRenderer$remember(int x, int y, int z, CallbackInfoReturnable<Holder<Biome>> callback) {
        unifiedRenderer$missing = callback.getReturnValue();
    }
}
