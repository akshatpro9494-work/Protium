package dev.unifiedrenderer.integration.mixin.features;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.Keys;
import dev.unifiedrenderer.integration.features.performance.Performance;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Options.class, remap = false)
abstract class KeysMixin {
    /** Before the game reads its options, which hold the keys that the player chose. */
    @ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE", target = "Ljava/util/stream/Stream;toArray(Ljava/util/function/IntFunction;)[Ljava/lang/Object;"))
    private Object[] unifiedRenderer$keys(Object[] keys) { return keys instanceof KeyMapping[] known ? Keys.added(known) : keys; }

    @Mixin(value = Minecraft.class, remap = false)
    abstract static class Pressed {
        @Inject(method = "handleKeybinds", at = @At("HEAD"))
        private void unifiedRenderer$pressed(CallbackInfo callback) { if (Features.ACTIVE) Keys.pressed(); }

        @Inject(method = "runTick", at = @At("HEAD"))
        private void unifiedRenderer$frame(CallbackInfo callback) { Performance.frame(); }
    }
}
