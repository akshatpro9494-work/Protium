package dev.unifiedrenderer.integration.mixin.features;

import net.minecraft.client.gui.Font;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = GuiTextRenderState.class, remap = false)
public interface GuiTextAccess {
    @Accessor("font") Font unifiedRenderer$font();
    @Accessor("text") FormattedCharSequence unifiedRenderer$text();
    @Accessor("x") int unifiedRenderer$x();
    @Accessor("y") int unifiedRenderer$y();
    @Accessor("color") int unifiedRenderer$color();
    @Accessor("backgroundColor") int unifiedRenderer$background();
    @Accessor("dropShadow") boolean unifiedRenderer$shadow();
    @Accessor("includeEmpty") boolean unifiedRenderer$empty();
}
