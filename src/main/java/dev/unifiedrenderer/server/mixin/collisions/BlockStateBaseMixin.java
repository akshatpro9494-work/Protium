package dev.unifiedrenderer.server.mixin.collisions;

import dev.unifiedrenderer.server.FixedShape;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/** Remembers its {@link FixedShape}. */
@Mixin(value = BlockBehaviour.BlockStateBase.class, remap = false)
abstract class BlockStateBaseMixin implements FixedShape {
    @Unique private VoxelShape unifiedRenderer$shape;
    @Unique private boolean unifiedRenderer$known;

    @Shadow public abstract Block getBlock();

    @Override public VoxelShape unifiedRenderer$fixedShape() {
        if (!unifiedRenderer$known) {
            var block = getBlock();
            if (!OWN_COLLISION.get(block.getClass())) {
                if (!((BlockBehaviourAccess) block).getHasCollision()) unifiedRenderer$shape = Shapes.empty();
                else if (!OWN_SHAPE.get(block.getClass())) unifiedRenderer$shape = Shapes.block();
            }
            unifiedRenderer$known = true;
        }
        return unifiedRenderer$shape;
    }
}
