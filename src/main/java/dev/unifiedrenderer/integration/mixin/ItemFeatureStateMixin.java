package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.item.ItemModelResolver;
import net.minecraft.client.renderer.item.ItemStackRenderState;
import net.minecraft.world.entity.ItemOwner;
import net.minecraft.world.item.ItemDisplayContext;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = ItemStackRenderState.class, remap = false)
abstract class ItemFeatureStateMixin implements GameFeatureInputs.ItemState {
    @Unique private GameFeatureInputs.ItemIdentity unifiedRenderer$featureItem;

    @Override
    public void unifiedRenderer$featureItem(GameFeatureInputs.ItemIdentity item) {
        unifiedRenderer$featureItem = item;
    }

    @Inject(method = "clear", at = @At("HEAD"))
    private void unifiedRenderer$clearItem(CallbackInfo callback) {
        unifiedRenderer$featureItem = null;
    }

    @Inject(method = "submit", at = @At("HEAD"))
    private void unifiedRenderer$enterItem(CallbackInfo callback) {
        GameFeatureInputs.enterItem(unifiedRenderer$featureItem);
    }

    @Inject(method = "submit", at = @At("RETURN"))
    private void unifiedRenderer$exitItem(CallbackInfo callback) {
        GameFeatureInputs.exitItem();
    }

    @Mixin(value = ItemModelResolver.class, remap = false)
    abstract static class Resolver {
        @Inject(method = "appendItemLayers", at = @At("HEAD"))
        private void unifiedRenderer$captureItem(ItemStackRenderState state, ItemStack stack, ItemDisplayContext context,
                Level level, ItemOwner owner, int seed, CallbackInfo callback) {
            if (GameFeatureInputs.TAG_ITEMS) {
                ((GameFeatureInputs.ItemState) state).unifiedRenderer$featureItem(GameFeatureInputs.ItemIdentity.of(stack));
            }
        }
    }
}
