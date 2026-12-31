package dev.unifiedrenderer.server.mixin.redstone;

import dev.unifiedrenderer.server.Signals;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.redstone.DefaultRedstoneWireEvaluator;
import net.minecraft.world.level.redstone.RedstoneWireEvaluator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = DefaultRedstoneWireEvaluator.class, remap = false)
abstract class DefaultRedstoneWireEvaluatorMixin extends RedstoneWireEvaluator {
    private DefaultRedstoneWireEvaluatorMixin(RedstoneWireBlock wire) { super(wire); }

    @Inject(method = "calculateTargetStrength", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$power(Level level, BlockPos place, CallbackInfoReturnable<Integer> info) {
        var signals = level instanceof Signals.Owner owner ? owner.unifiedRenderer$signals() : null;
        if (signals != null) info.setReturnValue(signals.wirePower(place, wireBlock));
    }
}
