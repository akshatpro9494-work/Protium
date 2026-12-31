package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.GameRenderedEnvironment;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Exact engine-level lifecycle owner event; independent of native snapshot world/history epochs. */
@Mixin(value=Minecraft.class,remap=false)
abstract class GameRenderedEnvironmentLifecycleMixin {
    @Inject(method="updateLevelInEngines(Lnet/minecraft/client/multiplayer/ClientLevel;Z)V",at=@At("HEAD"),require=1)
    private void unifiedRenderer$actualEnvironmentLevelInstall(ClientLevel level,boolean stopSounds,CallbackInfo callback){
        GameRenderedEnvironment.beforeLevelEngineUpdate(level);
        SceneInputSession.onLevelEngineUpdate();
    }
}
