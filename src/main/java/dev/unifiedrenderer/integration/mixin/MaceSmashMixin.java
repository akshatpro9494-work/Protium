package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.CompanionValues;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.core.BlockPos;
import net.minecraft.util.ParticleUtils;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.LevelAccessor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Tells the pack where a mace struck the ground. */
@Mixin(value = ParticleUtils.class, remap = false)
abstract class MaceSmashMixin {
    @Inject(method = "spawnSmashAttackParticles", at = @At("HEAD"))
    private static void unifiedRenderer$smash(LevelAccessor level, BlockPos place, int count, CallbackInfo callback) {
        if (RenderMode.CURRENT.rendersNatively()) CompanionValues.smash(place);
    }

    @Mixin(value = MultiPlayerGameMode.class, remap = false)
    abstract static class Attack {
        @Inject(method = "attack", at = @At("HEAD"))
        private void unifiedRenderer$attack(Player player, Entity target, CallbackInfo callback) {
            if (RenderMode.CURRENT.rendersNatively()) CompanionValues.attack(player);
        }
    }
}
