package dev.unifiedrenderer.server.mixin.explosions;

import dev.unifiedrenderer.server.BlastArea;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ExplosionDamageCalculator;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

@Mixin(value = ServerExplosion.class, remap = false)
abstract class ServerExplosionMixin {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private Vec3 center;
    @Shadow @Final private float radius;
    @Shadow @Final private ExplosionDamageCalculator damageCalculator;

    @Inject(method = "calculateExplodedPositions", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$find(CallbackInfoReturnable<List<BlockPos>> info) {
        if (BlastArea.knows(damageCalculator)) info.setReturnValue(new ObjectArrayList<>(new BlastArea(level, (ServerExplosion) (Object) this, damageCalculator).find(center, radius)));
    }
}
