package dev.unifiedrenderer.server.mixin.hoppers;

import com.llamalad7.mixinextras.sugar.Local;
import dev.unifiedrenderer.server.Nearby;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.world.WorldlyContainerHolder;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.entity.Hopper;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A hopper with no container above looks for carts and then for items there, every tick. Where there is no creature at all, one look is enough. */
@Mixin(value = HopperBlockEntity.class, remap = false)
abstract class HopperBlockEntityMixin extends RandomizableContainerBlockEntity {
    @Shadow private NonNullList<ItemStack> items;
    @Unique private Nearby unifiedRenderer$above;

    private HopperBlockEntityMixin(BlockEntityType<?> type, BlockPos place, BlockState state) { super(type, place, state); }

    /** As in the class above, without an iterator. */
    @Override public boolean isEmpty() {
        if (lootTable != null) return super.isEmpty();
        for (int slot = 0; slot < items.size(); slot++) if (!items.get(slot).isEmpty()) return false;
        return true;
    }

    @Inject(method = "suckInItems", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/entity/HopperBlockEntity;getSourceContainer(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/level/block/entity/Hopper;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;)Lnet/minecraft/world/Container;"), cancellable = true)
    private static void unifiedRenderer$nothingAbove(Level level, Hopper hopper, CallbackInfoReturnable<Boolean> info, @Local BlockState above) {
        if (hopper.getClass() != HopperBlockEntity.class || above.hasBlockEntity() || above.getBlock() instanceof WorldlyContainerHolder || !(level instanceof Nearby.World world)) return;
        var self = (HopperBlockEntityMixin) (Object) hopper;
        if (self.unifiedRenderer$above == null) {
            var place = self.getBlockPos();
            var items = hopper.getSuckAabb().move(place.getX(), place.getY(), place.getZ());
            // Together with the box in which the game looks for carts: the block above.
            self.unifiedRenderer$above = new Nearby(items.minmax(new AABB(place.above())));
        }
        if (!self.unifiedRenderer$above.maybeAny(world.unifiedRenderer$storage())) info.setReturnValue(false);
    }
}
