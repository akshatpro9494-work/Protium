package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.renderer.EndFlashState;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * The game may place an End flash below the horizon. A pack lets it cast the shadows, so Iris keeps it 5 to 60 degrees above.
 * The angle is chosen once per flash and also steers its sound and its picture in the sky.
 */
@Mixin(value = EndFlashState.class, remap = false)
abstract class PackEndFlashMixin {
    @Redirect(method = "calculateFlashParameters", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/util/Mth;randomBetween(Lnet/minecraft/util/RandomSource;FF)F"))
    private float unifiedRenderer$aboveHorizon(RandomSource random, float lowest, float highest) {
        return RenderMode.CURRENT.rendersNatively() ? -Mth.randomBetween(random, 5, 60) : Mth.randomBetween(random, lowest, highest);
    }
}
