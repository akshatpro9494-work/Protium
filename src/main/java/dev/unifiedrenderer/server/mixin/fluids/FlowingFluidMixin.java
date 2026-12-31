package dev.unifiedrenderer.server.mixin.fluids;

import dev.unifiedrenderer.server.Downhill;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value = FlowingFluid.class, remap = false)
abstract class FlowingFluidMixin {
    // The game asks the fluid itself here.
    @Shadow protected abstract int getSlopeFindDistance(LevelReader level);
    @Shadow private boolean canPassThrough(BlockGetter level, BlockPos from, BlockState state, Direction side, BlockPos to, BlockState next, FluidState there) { throw new AssertionError(); }

    @Inject(method = "getSlopeDistance", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$search(LevelReader level, BlockPos start, int step, Direction from, BlockState state, @Coerce Object blocks, CallbackInfoReturnable<Integer> info) {
        int most = getSlopeFindDistance(level);
        if (step != 1 || most > Downhill.MOST) return;
        // It is this one.
        info.setReturnValue(Downhill.distance((Downhill.Blocks) blocks, (place, own, side, to, next) -> canPassThrough(level, place, own, side, to, next, next.getFluidState()), start, state, from, most));
    }
}
