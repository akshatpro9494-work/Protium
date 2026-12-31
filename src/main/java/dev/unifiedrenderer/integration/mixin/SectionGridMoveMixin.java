package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * When the camera enters another chunk, the game resets a row of sections and takes the lock of the terrain buffers for
 * each of them. The threads that build terrain take it in between, so a frame waited up to 20 ms. Here the lock is taken
 * once for the whole move; it is reentrant, and nothing takes another lock while it is held.
 */
@Mixin(value = LevelRenderer.class, remap = false)
abstract class SectionGridMoveMixin {
    @Shadow private SectionRenderDispatcher sectionRenderDispatcher;
    @Unique private SectionPos unifiedRenderer$center;

    @WrapOperation(method = "repositionCamera", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/ViewArea;repositionCamera(Lnet/minecraft/core/SectionPos;)Z"), require = 1)
    private boolean unifiedRenderer$moveAtOnce(ViewArea area, SectionPos center, Operation<Boolean> move) {
        if (center.equals(unifiedRenderer$center) || !RenderMode.CURRENT.rendersNatively()) return move.call(area, center);
        unifiedRenderer$center = center;
        sectionRenderDispatcher.lock();
        try { return move.call(area, center); }
        finally { sectionRenderDispatcher.unlock(); }
    }
}
