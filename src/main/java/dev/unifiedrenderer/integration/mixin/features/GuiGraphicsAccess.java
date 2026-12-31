package dev.unifiedrenderer.integration.mixin.features;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.state.gui.GuiRenderState;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = GuiGraphicsExtractor.class, remap = false)
public interface GuiGraphicsAccess {
    @Accessor("guiRenderState") GuiRenderState unifiedRenderer$elements();
    @Accessor("guiSprites") TextureAtlas unifiedRenderer$sprites();
}
