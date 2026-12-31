package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.feature.FlameFeatureRenderer;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = FlameFeatureRenderer.class, remap = false)
abstract class FlameFeatureEmissionMixin {
    @Shadow
    private void prepare(FlameFeatureRenderer.Submit submit, VertexConsumer output, TextureAtlasSprite first, TextureAtlasSprite second) {
        throw new AssertionError();
    }

    @Redirect(method = "buildGroup", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/feature/FlameFeatureRenderer;prepare(Lnet/minecraft/client/renderer/feature/FlameFeatureRenderer$Submit;Lcom/mojang/blaze3d/vertex/VertexConsumer;Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;)V"))
    private void unifiedRenderer$prepareFlame(FlameFeatureRenderer renderer, FlameFeatureRenderer.Submit submit, VertexConsumer output,
                                              TextureAtlasSprite first, TextureAtlasSprite second) {
        boolean capture = GameFeatureInputs.capturing() && GameFeatureInputs.beginEmission(submit, submit.pose(), "FLAME", null, null, null, null);
        if (capture) GameFeatureInputs.useSharedBuilder();
        boolean rendered = false;
        try {
            prepare(submit, output, first, second);
            rendered = true;
        } finally {
            if (capture) GameFeatureInputs.endEmission(rendered);
        }
    }
}
