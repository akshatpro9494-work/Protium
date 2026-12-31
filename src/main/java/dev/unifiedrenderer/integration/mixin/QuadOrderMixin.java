package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.CompactVectorArray;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.renderpearl.api.pipeline.IndexType;
import dev.unifiedrenderer.integration.entities.ModelBoxes;
import dev.unifiedrenderer.integration.entities.QuadOrder;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;

/** See {@link QuadOrder}. */
@Mixin(value = MeshData.SortState.class, remap = false)
abstract class QuadOrderMixin {
    @Shadow @Final private CompactVectorArray centroids;
    @Shadow @Final private IndexType indexType;

    @Inject(method = "writeSortedIndexBuffer", at = @At("HEAD"), cancellable = true, require = 1)
    private void unifiedRenderer$writeOrder(ByteBuffer to, VertexSorting sorting, CallbackInfo callback) {
        if (ModelBoxes.active() && QuadOrder.write(centroids, indexType, to, sorting)) callback.cancel();
    }
}
