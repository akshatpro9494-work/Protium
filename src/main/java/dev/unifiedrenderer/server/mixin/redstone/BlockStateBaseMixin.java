package dev.unifiedrenderer.server.mixin.redstone;

import dev.unifiedrenderer.server.Signals;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Remembers whether it can give a signal, and whether it conducts one where that does not depend on the place. */
@Mixin(value = BlockBehaviour.BlockStateBase.class, remap = false)
abstract class BlockStateBaseMixin implements Signals.State {
    /** The rule of every block that names none: it conducts if it is a whole cube. */
    @Unique private static final BlockBehaviour.StatePredicate unifiedRenderer$ORDINARY = ((PropertiesAccess) BlockBehaviour.Properties.of()).unifiedRenderer$conducts();
    @Unique private static final byte unifiedRenderer$UNKNOWN = 0, unifiedRenderer$NO = 1, unifiedRenderer$YES = 2, unifiedRenderer$ASK = 3;

    @Shadow @Final private BlockBehaviour.StatePredicate isRedstoneConductor;
    @Unique private byte unifiedRenderer$conducts, unifiedRenderer$gives, unifiedRenderer$power = -1;

    @Shadow public abstract Block getBlock();
    @Shadow protected abstract BlockState asState();
    @Shadow public abstract boolean isRedstoneConductor(BlockGetter level, BlockPos place);

    @Override public boolean unifiedRenderer$givesSignal() {
        if (unifiedRenderer$gives == unifiedRenderer$UNKNOWN) unifiedRenderer$gives = Signals.GIVES.get(getBlock().getClass()) ? unifiedRenderer$YES : unifiedRenderer$NO;
        return unifiedRenderer$gives == unifiedRenderer$YES;
    }

    @Override public boolean unifiedRenderer$conducts(BlockGetter level, int x, int y, int z) {
        if (unifiedRenderer$conducts == unifiedRenderer$UNKNOWN) {
            if (isRedstoneConductor != unifiedRenderer$ORDINARY || getBlock().hasDynamicShape()) unifiedRenderer$conducts = unifiedRenderer$ASK;
            else unifiedRenderer$conducts = isRedstoneConductor(EmptyBlockGetter.INSTANCE, BlockPos.ZERO) ? unifiedRenderer$YES : unifiedRenderer$NO;
        }
        return unifiedRenderer$conducts == unifiedRenderer$YES || unifiedRenderer$conducts == unifiedRenderer$ASK && isRedstoneConductor(level, new BlockPos(x, y, z));
    }

    @Override public int unifiedRenderer$power() {
        if (unifiedRenderer$power < 0) unifiedRenderer$power = asState().getValue(RedstoneWireBlock.POWER).byteValue();
        return unifiedRenderer$power;
    }

    @Inject(method = "initCache", at = @At("RETURN"))
    private void unifiedRenderer$forget(CallbackInfo info) { unifiedRenderer$conducts = unifiedRenderer$UNKNOWN; }
}
