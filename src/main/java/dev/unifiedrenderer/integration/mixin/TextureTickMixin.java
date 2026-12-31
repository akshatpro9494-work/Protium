package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** The frame that runs a tick is the longest of all, and the animated textures take a third of the difference. The next frame draws them. */
@Mixin(value = Minecraft.class, remap = false)
abstract class TextureTickMixin {
    @Shadow @Final private net.minecraft.client.resources.model.sprite.AtlasManager atlasManager;
    @Unique private boolean unifiedRenderer$texturesDue;

    @WrapOperation(method = "runTick", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/resources/model/sprite/AtlasManager;tick()V"), require = 1)
    private void unifiedRenderer$later(net.minecraft.client.resources.model.sprite.AtlasManager textures, Operation<Void> original) {
        if (PlainTerrain.active()) unifiedRenderer$texturesDue = true;
        else original.call(textures);
    }

    @Inject(method = "runTick", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$now(CallbackInfo callback) {
        if (!unifiedRenderer$texturesDue) return;
        unifiedRenderer$texturesDue = false;
        atlasManager.tick();
    }
}
