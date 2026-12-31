package dev.unifiedrenderer.server.mixin.collisions;

import com.google.common.collect.AbstractIterator;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.server.FixedShape;
import dev.unifiedrenderer.server.LargeShapes;
import dev.unifiedrenderer.server.PlacedCube;
import dev.unifiedrenderer.server.SectionReader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Cursor3D;
import net.minecraft.world.level.BlockCollisions;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CollisionGetter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.BooleanOp;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.MinecartCollisionContext;
import net.minecraft.world.phys.shapes.PositionCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.BiFunction;

/**
 * The blocks in the way of a box, in the order of the game. The game also looks at every block around the box, because a fence reaches out of its place;
 * here that happens only where the section has such blocks ({@link LargeShapes}), and sections of air are passed over whole.
 */
@Mixin(value = BlockCollisions.class, remap = false)
abstract class BlockCollisionsMixin<T> extends AbstractIterator<T> {
    @Shadow @Final private AABB box;
    @Shadow @Final private CollisionContext context;
    @Shadow @Final private BlockPos.MutableBlockPos pos;
    @Shadow @Final private CollisionGetter collisionGetter;
    @Shadow @Final private boolean onlySuffocatingBlocks;
    @Shadow @Final private BiFunction<BlockPos.MutableBlockPos, VoxelShape, T> resultProvider;

    @Unique private int unifiedRenderer$minX, unifiedRenderer$minY, unifiedRenderer$minZ, unifiedRenderer$maxX, unifiedRenderer$maxY, unifiedRenderer$maxZ;
    /** The next block to look at. */
    @Unique private int unifiedRenderer$x, unifiedRenderer$y, unifiedRenderer$z;
    /** The shape of the box, made when a block first needs it. */
    @Unique private VoxelShape unifiedRenderer$shape;
    /** Where the last block was: its chunk (null where none is loaded), and a reader of its section, which is null where the chunk is of another kind. */
    @Unique private BlockGetter unifiedRenderer$chunk;
    @Unique private SectionReader unifiedRenderer$section;
    @Unique private int unifiedRenderer$sectionX, unifiedRenderer$sectionY, unifiedRenderer$sectionZ;
    /** The mover leaves out blocks by a rule of its own, as a minecart does with those under a slope. */
    @Unique private boolean unifiedRenderer$chooses;
    @Unique private boolean unifiedRenderer$entered, unifiedRenderer$nothing, unifiedRenderer$large;

    @Shadow private BlockGetter getChunk(int x, int z) { throw new AssertionError(); }

    @WrapOperation(method = "<init>(Lnet/minecraft/world/level/CollisionGetter;Lnet/minecraft/world/phys/shapes/CollisionContext;Lnet/minecraft/world/phys/AABB;ZLjava/util/function/BiFunction;)V",
            at = @At(value = "NEW", target = "(IIIIII)Lnet/minecraft/core/Cursor3D;"))
    private Cursor3D unifiedRenderer$bounds(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, Operation<Cursor3D> unused) {
        unifiedRenderer$x = unifiedRenderer$minX = minX;
        unifiedRenderer$y = unifiedRenderer$minY = minY;
        unifiedRenderer$z = unifiedRenderer$minZ = minZ;
        unifiedRenderer$maxX = maxX;
        unifiedRenderer$maxY = maxY;
        unifiedRenderer$maxZ = maxZ;
        unifiedRenderer$chooses = !(context instanceof PositionCollisionContext) && (!(context instanceof EntityCollisionContext) || context instanceof MinecartCollisionContext);
        return null;
    }

    @WrapOperation(method = "<init>(Lnet/minecraft/world/level/CollisionGetter;Lnet/minecraft/world/phys/shapes/CollisionContext;Lnet/minecraft/world/phys/AABB;ZLjava/util/function/BiFunction;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/phys/shapes/Shapes;create(Lnet/minecraft/world/phys/AABB;)Lnet/minecraft/world/phys/shapes/VoxelShape;"))
    private VoxelShape unifiedRenderer$later(AABB box, Operation<VoxelShape> unused) { return null; }

    @Inject(method = "computeNext", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$computeNext(CallbackInfoReturnable<T> info) { info.setReturnValue(unifiedRenderer$next()); }

    @Unique private T unifiedRenderer$next() {
        int minX = unifiedRenderer$minX, maxX = unifiedRenderer$maxX;
        for (; unifiedRenderer$z <= unifiedRenderer$maxZ; unifiedRenderer$z++, unifiedRenderer$y = unifiedRenderer$minY) {
            int z = unifiedRenderer$z, outsideZ = z == unifiedRenderer$minZ || z == unifiedRenderer$maxZ ? 1 : 0;
            for (; unifiedRenderer$y <= unifiedRenderer$maxY; unifiedRenderer$y++, unifiedRenderer$x = minX) {
                int y = unifiedRenderer$y, outside = outsideZ + (y == unifiedRenderer$minY || y == unifiedRenderer$maxY ? 1 : 0);
                for (int x; (x = unifiedRenderer$x) <= maxX; ) {
                    if (!unifiedRenderer$entered || x >> 4 != unifiedRenderer$sectionX || y >> 4 != unifiedRenderer$sectionY || z >> 4 != unifiedRenderer$sectionZ) unifiedRenderer$enter(x, y, z);
                    if (unifiedRenderer$nothing || outside > 0 && !unifiedRenderer$large) {
                        unifiedRenderer$x = (x | 15) + 1;
                        continue;
                    }
                    unifiedRenderer$x = x + 1;
                    // On how many sides the block lies beside the box: a corner is never looked at, an edge only for a moving piston, a face for a large shape.
                    int beside = x == minX || x == maxX ? outside + 1 : outside;
                    if (beside == 3 || beside > 0 && !unifiedRenderer$large) continue;
                    var hit = unifiedRenderer$look(x, y, z, beside);
                    if (hit != null) return resultProvider.apply(pos, hit);
                }
            }
        }
        return endOfData();
    }

    @Unique private void unifiedRenderer$enter(int x, int y, int z) {
        unifiedRenderer$entered = true;
        unifiedRenderer$sectionX = x >> 4;
        unifiedRenderer$sectionY = y >> 4;
        unifiedRenderer$sectionZ = z >> 4;
        unifiedRenderer$chunk = getChunk(x, z);
        unifiedRenderer$section = null;
        unifiedRenderer$large = true;
        unifiedRenderer$nothing = unifiedRenderer$chunk == null;
        if (!(unifiedRenderer$chunk instanceof LevelChunk chunk)) return;
        int index = chunk.getSectionIndex(y);
        var sections = chunk.getSections();
        var section = index < 0 || index >= sections.length || sections[index].hasOnlyAir() ? null : sections[index];
        unifiedRenderer$nothing = section == null;
        if (section == null) return;
        (unifiedRenderer$section = new SectionReader()).open(section);
        unifiedRenderer$large = ((LargeShapes) section).unifiedRenderer$hasLarge();
    }

    /** What the block has in the way of the box, or null. */
    @Unique private VoxelShape unifiedRenderer$look(int x, int y, int z, int beside) {
        pos.set(x, y, z);
        var state = unifiedRenderer$section != null ? unifiedRenderer$section.at(x, y, z) : unifiedRenderer$chunk.getBlockState(pos);
        var shape = ((FixedShape) state).unifiedRenderer$fixedShape();
        if (shape == Shapes.empty()) return null;
        if (onlySuffocatingBlocks && !state.isSuffocating(unifiedRenderer$chunk, pos)) return null;
        if (beside == 1 && !state.hasLargeCollisionShape() || beside == 2 && !state.is(Blocks.MOVING_PISTON)) return null;
        if (shape == null || unifiedRenderer$chooses) shape = context.getCollisionShape(state, collisionGetter, pos);
        if (shape == Shapes.block()) return box.intersects(x, y, z, x + 1.0, y + 1.0, z + 1.0) ? new PlacedCube(x, y, z) : null;
        if (shape.isEmpty()) return null;
        shape = shape.move(pos);
        if (unifiedRenderer$shape == null) unifiedRenderer$shape = Shapes.create(box);
        return Shapes.joinIsNotEmpty(shape, unifiedRenderer$shape, BooleanOp.AND) ? shape : null;
    }
}
