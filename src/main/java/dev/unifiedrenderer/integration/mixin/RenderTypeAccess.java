package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.pipeline.RenderPipeline;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = RenderType.class, remap = false)
public interface RenderTypeAccess {
    /** The one that does not belong to a stage of the game's own order-independent blending. */
    @Accessor("nonOitPipeline") RenderPipeline unifiedRenderer$pipeline();
}
