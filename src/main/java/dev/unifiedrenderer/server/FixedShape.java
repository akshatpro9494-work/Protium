package dev.unifiedrenderer.server;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.VoxelShape;

/** What a block has in the way, where that is a whole cube or nothing for everybody and everywhere, as with most of the ground, grass and air. */
public interface FixedShape {
    /** The shape, or null where the block has to be asked. */
    VoxelShape unifiedRenderer$fixedShape();

    /** Kinds of blocks that say themselves what they have in the way. All others have nothing there or their shape, as they were made. */
    ClassValue<Boolean> OWN_COLLISION = declaring("getCollisionShape");
    /** Kinds of blocks that say themselves which shape they have. All others are whole cubes. */
    ClassValue<Boolean> OWN_SHAPE = declaring("getShape");

    private static ClassValue<Boolean> declaring(String method) {
        return new ClassValue<>() {
            @Override protected Boolean computeValue(Class<?> type) {
                try {
                    for (var kind = type; kind != BlockBehaviour.class; kind = kind.getSuperclass()) if (has(kind)) return true;
                    return false;
                } catch (LinkageError unknown) {
                    return true;
                }
            }

            private boolean has(Class<?> kind) {
                try {
                    kind.getDeclaredMethod(method, BlockState.class, BlockGetter.class, BlockPos.class, CollisionContext.class);
                    return true;
                } catch (NoSuchMethodException none) {
                    return false;
                }
            }
        };
    }
}
