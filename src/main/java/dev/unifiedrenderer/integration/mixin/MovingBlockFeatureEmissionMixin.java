package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.feature.MovingBlockFeatureRenderer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.CardinalLighting;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(value = MovingBlockFeatureRenderer.class, remap = false)
abstract class MovingBlockFeatureEmissionMixin {
    @Shadow @Final private PoseStack poseStack;

    @WrapOperation(method = "buildGroup", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/block/ModelBlockRenderer;tesselateBlock(Lnet/minecraft/client/renderer/block/BlockQuadOutput;FFFLnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;J)V"), require = 1)
    private void unifiedRenderer$movingBlock(ModelBlockRenderer renderer, BlockQuadOutput output,
                                             float x, float y, float z, BlockAndTintGetter world,
                                             BlockPos pos, BlockState state, BlockStateModel model, long seed,
                                             Operation<Void> original, @Local MovingBlockFeatureRenderer.Submit submit) {
        boolean capture = GameFeatureInputs.capturing() && GameFeatureInputs.beginEmission(
                submit, poseStack.last(), "MOVING_BLOCK", null, null, null, null);
        boolean rendered = false;
        var moving = submit.movingBlockRenderState();
        var lighting = moving.cardinalLighting;
        try {
            // The pack lights every face itself, so none may carry the game's shading.
            if (capture) moving.cardinalLighting = new CardinalLighting(lighting.up(), lighting.up(), lighting.up(), lighting.up(), lighting.up(), lighting.up());
            original.call(renderer, output, x, y, z, world, pos, state, model, seed);
            rendered = true;
        } finally {
            moving.cardinalLighting = lighting;
            if (capture) GameFeatureInputs.endEmission(rendered);
        }
    }
}
