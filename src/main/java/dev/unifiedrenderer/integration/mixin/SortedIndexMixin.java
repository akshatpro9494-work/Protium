package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.MeshData;
import dev.unifiedrenderer.integration.QuadIndices;
import dev.unifiedrenderer.integration.RenderMode;
import it.unimi.dsi.fastutil.ints.IntConsumer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Water is drawn from the game's sorted indices. */
@Mixin(value = MeshData.SortState.class, remap = false)
abstract class SortedIndexMixin {
    @ModifyVariable(method = "writeIndices([ILit/unimi/dsi/fastutil/ints/IntConsumer;)V", at = @At("HEAD"), argsOnly = true, require = 1)
    private static IntConsumer unifiedRenderer$turnTriangles(IntConsumer indices) {
        return RenderMode.CURRENT.rendersNatively() ? QuadIndices.turned(indices) : indices;
    }
}
