package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.shader.runtime.EndRoute;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.entity.EnderDragonRenderer;
import net.minecraft.client.renderer.entity.state.EntityRenderState;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = EntityRenderDispatcher.class, remap = false)
abstract class EntityFeatureInputsMixin {
    @Redirect(method = "submit", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/EntityRenderer;submit(Lnet/minecraft/client/renderer/entity/state/EntityRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private <S extends EntityRenderState> void unifiedRenderer$submitEntity(EntityRenderer<?, S> renderer, S state,
            PoseStack pose, SubmitNodeCollector collector, CameraRenderState camera) {
        var previous = GameFeatureInputs.enterEntity(state);
        try {
            renderer.submit(state, pose, collector, camera);
        } finally {
            GameFeatureInputs.exitOwner(previous);
        }
    }

    @Mixin(value = EnderDragonRenderer.class, remap = false)
    abstract static class EndDragon {
        private static final String CUSTOM_DRAW = "Lnet/minecraft/client/renderer/SubmitNodeCollector;submitCustomGeometry(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/rendertype/RenderType;Lnet/minecraft/client/renderer/SubmitNodeCollector$CustomGeometryRenderer;)V";

        @Redirect(method = "submitCrystalBeams(FFFFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;I)V",
                at = @At(value = "INVOKE", target = CUSTOM_DRAW), require = 1)
        private static void unifiedRenderer$submitEndBeam(SubmitNodeCollector collector, PoseStack pose, RenderType type,
                SubmitNodeCollector.CustomGeometryRenderer geometry) {
            unifiedRenderer$submitEndRoute(EndRoute.BEAM, collector, pose, type, geometry);
        }

        @Redirect(method = "submitRays(Lcom/mojang/blaze3d/vertex/PoseStack;FLnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/rendertype/RenderType;)V",
                at = @At(value = "INVOKE", target = CUSTOM_DRAW), require = 1)
        private static void unifiedRenderer$submitEndDeathRays(SubmitNodeCollector collector, PoseStack pose, RenderType type,
                SubmitNodeCollector.CustomGeometryRenderer geometry) {
            unifiedRenderer$submitEndRoute(EndRoute.DEATH_RAYS, collector, pose, type, geometry);
        }

        private static void unifiedRenderer$submitEndRoute(EndRoute route, SubmitNodeCollector collector, PoseStack pose, RenderType type,
                SubmitNodeCollector.CustomGeometryRenderer geometry) {
            if (!GameFeatureInputs.capturing()) {
                collector.submitCustomGeometry(pose, type, geometry);
                return;
            }
            var previous = GameFeatureInputs.enterEndRoute(route);
            try { collector.submitCustomGeometry(pose, type, geometry); }
            finally { GameFeatureInputs.exitOwner(previous); }
        }
    }
}
