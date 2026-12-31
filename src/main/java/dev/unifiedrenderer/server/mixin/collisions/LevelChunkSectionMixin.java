package dev.unifiedrenderer.server.mixin.collisions;

import dev.unifiedrenderer.server.LargeShapes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Counts the {@link LargeShapes} of a section when somebody first moves through it, and keeps the number from then on. */
@Mixin(value = LevelChunkSection.class, remap = false)
abstract class LevelChunkSectionMixin implements LargeShapes {
    /** One more than there are, so that the zero of a new section means not counted. */
    @Unique private int unifiedRenderer$large;

    @Shadow @Final private PalettedContainer<BlockState> states;

    @Override public boolean unifiedRenderer$hasLarge() {
        if (unifiedRenderer$large == 0) {
            int[] count = {1};
            if (states.maybeHas(LargeShapes::isLarge)) states.count((state, number) -> { if (LargeShapes.isLarge(state)) count[0] += number; });
            unifiedRenderer$large = count[0];
        }
        return unifiedRenderer$large > 1;
    }

    @Inject(method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;", at = @At("RETURN"))
    private void unifiedRenderer$changed(int x, int y, int z, BlockState state, boolean lock, CallbackInfoReturnable<BlockState> info) {
        if (unifiedRenderer$large == 0) return;
        if (LargeShapes.isLarge(info.getReturnValue())) unifiedRenderer$large--;
        if (LargeShapes.isLarge(state)) unifiedRenderer$large++;
    }

    @Inject(method = {"recalcBlockCounts", "read"}, at = @At("RETURN"))
    private void unifiedRenderer$replaced(CallbackInfo info) { unifiedRenderer$large = 0; }
}
