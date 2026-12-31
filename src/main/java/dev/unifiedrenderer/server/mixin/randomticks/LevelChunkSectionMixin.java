package dev.unifiedrenderer.server.mixin.randomticks;

import dev.unifiedrenderer.server.TickingSections;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Tells its chunk which places tick at random. */
@Mixin(value = LevelChunkSection.class, remap = false)
abstract class LevelChunkSectionMixin implements TickingSections.Section {
    @Unique private TickingSections unifiedRenderer$chunk;
    @Unique private int unifiedRenderer$index;

    @Shadow public abstract boolean isRandomlyTicking();

    @Override public void unifiedRenderer$report(TickingSections to, int index) {
        unifiedRenderer$chunk = to;
        unifiedRenderer$index = index;
        to.replaced(index, isRandomlyTicking());
    }

    @Inject(method = "setBlockState(IIILnet/minecraft/world/level/block/state/BlockState;Z)Lnet/minecraft/world/level/block/state/BlockState;", at = @At("RETURN"))
    private void unifiedRenderer$changed(int x, int y, int z, BlockState state, boolean lock, CallbackInfoReturnable<BlockState> info) {
        if (unifiedRenderer$chunk != null) unifiedRenderer$chunk.changed(unifiedRenderer$index, isRandomlyTicking(), x, y, z, state);
    }

    @Inject(method = "recalcBlockCounts", at = @At("RETURN"))
    private void unifiedRenderer$counted(CallbackInfo info) {
        if (unifiedRenderer$chunk != null) unifiedRenderer$chunk.replaced(unifiedRenderer$index, isRandomlyTicking());
    }
}
