package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.TerrainRegionWorld;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value=RenderSectionRegion.class,remap=false)
abstract class RenderSectionRegionMixin implements TerrainRegionWorld {
    @Override @Accessor("level") public abstract ClientLevel unifiedRenderer$terrainLevel();
}
