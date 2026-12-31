package dev.unifiedrenderer.integration.mixin;

import com.mojang.renderpearl.api.buffers.GpuBuffer;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureAtlas;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = SkyRenderer.class, remap = false)
public interface SkyRendererAccess {
    @Accessor("topSkyBuffer") GpuBuffer unifiedRenderer$topSky();
    @Accessor("sunriseBuffer") GpuBuffer unifiedRenderer$sunrise();
    @Accessor("starBuffer") GpuBuffer unifiedRenderer$stars();
    @Accessor("starIndexCount") int unifiedRenderer$starIndexCount();
    @Accessor("sunBuffer") GpuBuffer unifiedRenderer$sun();
    @Accessor("moonBuffer") GpuBuffer unifiedRenderer$moon();
    @Accessor("endSkyBuffer") GpuBuffer unifiedRenderer$endSky();
    @Accessor("endFlashBuffer") GpuBuffer unifiedRenderer$endFlash();
    @Accessor("endSkyTexture") TextureHandle unifiedRenderer$endSkyTexture();
    @Accessor("celestialsAtlas") TextureAtlas unifiedRenderer$celestialsAtlas();
}
