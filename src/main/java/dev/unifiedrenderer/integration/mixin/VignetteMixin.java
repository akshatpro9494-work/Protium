package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.Hud;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The vignette darkens every pixel by its color. Where the player stands in full light that is black, which changes none of them. */
@Mixin(value = Hud.class, remap = false)
abstract class VignetteMixin {
    @WrapWithCondition(method = "extractVignette", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/gui/GuiGraphicsExtractor;blit(Lnet/minecraft/client/gui/GuiPipeline;Lnet/minecraft/resources/Identifier;IIFFIIIII)V"), require = 1)
    private boolean unifiedRenderer$darkens(GuiGraphicsExtractor graphics, net.minecraft.client.gui.GuiPipeline pipeline, Identifier texture, int x, int y, float u, float v,
                                            int width, int height, int textureWidth, int textureHeight, int color) {
        return !PlainTerrain.active() || (color & 0xFFFFFF) != 0;
    }
}
