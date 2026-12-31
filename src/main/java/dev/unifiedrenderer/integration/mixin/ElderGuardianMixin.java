package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.model.Model;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.texture.UvMapping;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** The elder guardian apparition bypasses EntityRenderDispatcher; give its model submit a scene owner. */
@Mixin(targets = "net.minecraft.client.particle.ElderGuardianParticleGroup$State", remap = false)
abstract class ElderGuardianMixin {
    @Redirect(method = "submit", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/SubmitNodeCollector;submitModel(Lnet/minecraft/client/model/Model;Ljava/lang/Object;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/rendertype/RenderType;IIILnet/minecraft/client/renderer/texture/UvMapping;I)V"), require = 1)
    private void unifiedRenderer$submitApparition(SubmitNodeCollector collector, Model<Object> model,
            Object state, PoseStack pose, RenderType type, int light, int overlay, int tint,
            UvMapping uv, int outline) {
        if (!GameFeatureInputs.TRANSLUCENT_ENTITIES || !GameFeatureInputs.capturing()) {
            collector.submitModel(model, state, pose, type, light, overlay, tint, uv, outline);
            return;
        }
        var previous = GameFeatureInputs.enterParticleModel(GameFeatureInputs.ELDER_GUARDIAN_PARTICLE);
        try { collector.submitModel(model, state, pose, type, light, overlay, tint, uv, outline); }
        finally { GameFeatureInputs.exitOwner(previous); }
    }
}
