package dev.unifiedrenderer.server.mixin.chunks;

import net.minecraft.server.level.SimulationChunkTracker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Every creature and every machine asks each tick whether its chunk is active. The last answers for chunks side by side are kept in a small table. */
@Mixin(value = SimulationChunkTracker.class, remap = false)
abstract class SimulationChunkTrackerMixin {
    @Unique private static final int unifiedRenderer$WIDTH = 32;

    @Unique private final long[] unifiedRenderer$chunks = new long[unifiedRenderer$WIDTH * unifiedRenderer$WIDTH];
    /** One more than the level, 0 for none. */
    @Unique private final short[] unifiedRenderer$levels = new short[unifiedRenderer$WIDTH * unifiedRenderer$WIDTH];

    @Unique private static int unifiedRenderer$slot(long chunk) { return (int) (chunk & unifiedRenderer$WIDTH - 1 | (chunk >> 32 & unifiedRenderer$WIDTH - 1) * unifiedRenderer$WIDTH); }

    @Inject(method = "getLevel(J)I", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$known(long chunk, CallbackInfoReturnable<Integer> info) {
        int slot = unifiedRenderer$slot(chunk);
        if (unifiedRenderer$chunks[slot] == chunk && unifiedRenderer$levels[slot] != 0) info.setReturnValue(unifiedRenderer$levels[slot] - 1);
    }

    @Inject(method = "getLevel(J)I", at = @At("RETURN"))
    private void unifiedRenderer$keep(long chunk, CallbackInfoReturnable<Integer> info) {
        int slot = unifiedRenderer$slot(chunk);
        unifiedRenderer$chunks[slot] = chunk;
        unifiedRenderer$levels[slot] = (short) (info.getReturnValueI() + 1);
    }

    @Inject(method = "setLevel", at = @At("HEAD"))
    private void unifiedRenderer$forget(long chunk, int level, CallbackInfo info) { unifiedRenderer$levels[unifiedRenderer$slot(chunk)] = 0; }
}
