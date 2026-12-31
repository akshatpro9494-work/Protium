package dev.unifiedrenderer.integration.mixin.features;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Where the window of a container is. */
@Mixin(value = AbstractContainerScreen.class, remap = false)
public interface WindowAccess {
    @Accessor("leftPos") int unifiedRenderer$left();
    @Accessor("topPos") int unifiedRenderer$top();
    @Accessor("imageWidth") int unifiedRenderer$width();
    @Accessor("imageHeight") int unifiedRenderer$height();
}
