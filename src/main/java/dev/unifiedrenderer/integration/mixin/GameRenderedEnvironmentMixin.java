package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.GameRenderedEnvironment;
import net.minecraft.client.renderer.GameRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Observe exact 26.3 renderer starts; no camera, game setting or rendering state is changed. */
@Mixin(value=GameRenderer.class,remap=false)
abstract class GameRenderedEnvironmentMixin {
    @Inject(method="render()V",at=@At("HEAD"),require=1)
    private void unifiedRenderer$actualEnvironmentFrame(CallbackInfo callback){
        GameRenderedEnvironment.beginRenderFrame((GameRenderer)(Object)this);
    }
    @Inject(method="renderLevel()V",at=@At("HEAD"),require=1)
    private void unifiedRenderer$actualEnvironmentWorld(CallbackInfo callback){
        GameRenderedEnvironment.beginWorldRender((GameRenderer)(Object)this);
    }
}
