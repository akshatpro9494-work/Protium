package dev.unifiedrenderer.integration.far;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.RenderShape;
import net.minecraft.world.level.block.state.BlockState;

import java.util.concurrent.atomic.AtomicReferenceArray;

/** What becomes of a block when several are combined to a wider one. */
final class FarBlocks {
    static final BlockState AIR = Blocks.AIR.defaultBlockState(), DARK = Blocks.DEEPSLATE.defaultBlockState();
    private static final AtomicReferenceArray<BlockState> COMBINED = new AtomicReferenceArray<>(Block.BLOCK_STATE_REGISTRY.size());

    private FarBlocks() {}

    /** Air for what is too thin to be seen from far away, such as plants and fences; water for what stands in it. */
    static BlockState combined(BlockState state) {
        int id = Block.BLOCK_STATE_REGISTRY.getId(state);
        if (id < 0) return AIR;
        var known = COMBINED.get(id);
        if (known == null) COMBINED.set(id, known = combine(state));
        return known;
    }

    private static BlockState combine(BlockState state) {
        if (state.isAir()) return AIR;
        if (state.isSolidRender() || state.getBlock() instanceof LiquidBlock) return state;
        boolean covers = false;
        if (state.getRenderShape() != RenderShape.INVISIBLE) {
            var shape = state.getShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (!shape.isEmpty()) {
                var bounds = shape.bounds();
                covers = bounds.minX <= 0 && bounds.minZ <= 0 && bounds.maxX >= 1 && bounds.maxZ >= 1;
            }
        }
        if (covers) return state;
        var fluid = state.getFluidState();
        return fluid.isEmpty() ? AIR : fluid.createLegacyBlock();
    }
}
