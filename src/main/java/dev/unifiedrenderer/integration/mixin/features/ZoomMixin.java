package dev.unifiedrenderer.integration.mixin.features;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.integration.features.Zoom;
import net.minecraft.client.Camera;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = Camera.class, remap = false)
abstract class ZoomMixin {
    /** The spyglass has done its part by then, so both multiply. */
    @ModifyReturnValue(method = "calculateFov", at = @At("RETURN"))
    private float unifiedRenderer$zoom(float fov) { return Zoom.fieldOfView(fov); }

    @Mixin(value = MouseHandler.class, remap = false)
    abstract static class Mouse {
        /** While no screen is open. */
        @Inject(method = "onScroll", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;isSpectator()Z"), cancellable = true)
        private void unifiedRenderer$zoom(long window, double x, double y, CallbackInfo callback) { if (Zoom.scroll(y == 0 ? -x : y)) callback.cancel(); }

        @WrapOperation(method = "turnPlayer", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/player/LocalPlayer;turn(DD)V"))
        private void unifiedRenderer$slower(LocalPlayer player, double x, double y, Operation<Void> turn) {
            double zoom = Zoom.magnification();
            turn.call(player, x / zoom, y / zoom);
        }
    }
}
