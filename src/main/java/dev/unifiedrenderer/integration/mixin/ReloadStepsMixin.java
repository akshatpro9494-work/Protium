package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.ReloadSteps;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.Executor;

/** A resource reload survives the world that closes while it runs. */
@Mixin(value = ReloadableResourceManager.class, remap = false)
abstract class ReloadStepsMixin {
    @ModifyVariable(method = "createReload", at = @At("HEAD"), argsOnly = true, ordinal = 1, require = 1)
    private Executor unifiedRenderer$rememberSteps(Executor renderThread) {
        return RenderMode.CURRENT == RenderMode.PLAY && renderThread instanceof Minecraft game ? new ReloadSteps(game) : renderThread;
    }

    @Mixin(value = Minecraft.class, remap = false)
    abstract static class Leave {
        @Inject(method = "disconnect(Lnet/minecraft/client/gui/screens/Screen;ZZ)V", at = @At("RETURN"), require = 1)
        private void unifiedRenderer$restoreSteps(Screen screen, boolean transfer, boolean stopSound, CallbackInfo callback) {
            ReloadSteps.restore((Minecraft) (Object) this);
        }
    }
}
