package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderer;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = BlockEntityRenderDispatcher.class, remap = false)
abstract class BlockEntityFeatureInputsMixin {
    @Redirect(method = "submit", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderer;submit(Lnet/minecraft/client/renderer/blockentity/state/BlockEntityRenderState;Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;Lnet/minecraft/client/renderer/state/level/CameraRenderState;)V"))
    private <S extends BlockEntityRenderState> void unifiedRenderer$submitBlockEntity(BlockEntityRenderer<?, S> renderer,
            S state, PoseStack pose, SubmitNodeCollector collector, CameraRenderState camera) {
        var previous = GameFeatureInputs.capturing()
                ? GameFeatureInputs.enterBlockEntity(((BlockEntityFeatureStateAccessor) state).unifiedRenderer$featureBlockState())
                : null;
        try {
            renderer.submit(state, pose, collector, camera);
        } finally {
            GameFeatureInputs.exitOwner(previous);
        }
    }
}
