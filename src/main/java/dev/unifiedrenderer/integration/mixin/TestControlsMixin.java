package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.TestTools;
import net.minecraft.client.KeyboardHandler;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Keeps the view of an automated test run. */
@Mixin(value = KeyboardHandler.class, remap = false)
abstract class TestControlsMixin {
    @Inject(method = "keyPress(JILnet/minecraft/client/input/KeyEvent;)V", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$holdKeys(long window, int action, KeyEvent key, CallbackInfo callback) {
        if (TestTools.ACTIVE != null && TestTools.ACTIVE.holdsInput()) callback.cancel();
    }

    @Mixin(value = MouseHandler.class, remap = false)
    abstract static class Mouse {
        @Inject(method = "onButton(JLnet/minecraft/client/input/MouseButtonInfo;I)V", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$holdButtons(long window, MouseButtonInfo button, int action, CallbackInfo callback) {
            if (TestTools.ACTIVE != null && TestTools.ACTIVE.holdsInput()) callback.cancel();
        }

        @Inject(method = "turnPlayer(D)V", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$holdCamera(double delta, CallbackInfo callback) {
            if (TestTools.ACTIVE != null && TestTools.ACTIVE.holdsInput()) callback.cancel();
        }
    }
}
