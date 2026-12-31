package dev.unifiedrenderer.server.mixin.redstone;

import dev.unifiedrenderer.server.Signals;
import net.minecraft.world.level.block.RedstoneWireBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** The game silences all wires while one of them asks what powers it. */
@Mixin(value = RedstoneWireBlock.class, remap = false)
abstract class RedstoneWireBlockMixin implements Signals.Wire {
    @Shadow private boolean shouldSignal;

    @Override public void unifiedRenderer$setSignals(boolean signals) { shouldSignal = signals; }
}
