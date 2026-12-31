package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.PoseStack;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.FirstPersonHandsAndItemsRenderer;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.client.renderer.state.level.FirstPersonHandsAndItemsRenderState;
import net.minecraft.client.renderer.state.level.PlayerRenderState;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = FirstPersonHandsAndItemsRenderer.class, remap = false)
abstract class HandFeatureInputsMixin {
    @Shadow
    private void submitArmWithItem(PlayerRenderState player, FirstPersonHandsAndItemsRenderState hands, float delta,
            float pitch, InteractionHand hand, float swing, ItemStack stack, float equip, PoseStack pose,
            SubmitNodeCollector collector, int light) { throw new AssertionError(); }

    @Redirect(method = "submitHandsWithItems", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/FirstPersonHandsAndItemsRenderer;submitArmWithItem(Lnet/minecraft/client/renderer/state/level/PlayerRenderState;Lnet/minecraft/client/renderer/state/level/FirstPersonHandsAndItemsRenderState;FFLnet/minecraft/world/InteractionHand;FLnet/minecraft/world/item/ItemStack;FLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/SubmitNodeCollector;I)V"),
            require = 2, allow = 2)
    private void unifiedRenderer$submitHand(FirstPersonHandsAndItemsRenderer renderer, PlayerRenderState player,
            FirstPersonHandsAndItemsRenderState hands, float delta, float pitch, InteractionHand hand, float swing,
            ItemStack stack, float equip, PoseStack pose, SubmitNodeCollector collector, int light) {
        var previous = GameFeatureInputs.enterHand(hand, stack);
        try {
            submitArmWithItem(player, hands, delta, pitch, hand, swing, stack, equip, pose, collector, light);
        } finally {
            GameFeatureInputs.exitOwner(previous);
        }
    }
}
