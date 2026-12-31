package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;

@Mixin(value = WeatherEffectRenderer.class, remap = false)
public interface WeatherGeometryAccess {
    @Invoker("prepareInstances")
    void unifiedRenderer$prepareWeather(VertexConsumer vertices, List<?> columns, Vec3 eye,
                                        float opacity, int radius, float intensity);
}
