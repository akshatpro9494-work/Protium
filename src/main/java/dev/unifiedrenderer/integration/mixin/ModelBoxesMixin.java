package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.QuadInstance;
import com.mojang.blaze3d.vertex.VertexConsumer;
import dev.unifiedrenderer.integration.entities.ModelBoxes;
import net.minecraft.client.model.geom.ModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/** See {@link ModelBoxes}. */
@Mixin(value = ModelPart.class, remap = false)
abstract class ModelBoxesMixin {
    @Shadow @Final private List<ModelPart.Cube> cubes;

    @Inject(method = "compile", at = @At("HEAD"), cancellable = true, require = 1)
    private void unifiedRenderer$writeBoxes(PoseStack.Pose pose, VertexConsumer to, int light, int overlay, int color, CallbackInfo callback) {
        if (ModelBoxes.active() && ModelBoxes.write(cubes, pose, to, light, overlay, color)) callback.cancel();
    }

    @Mixin(value = ModelPart.Cube.class, remap = false)
    abstract static class Cube implements ModelBoxes.Box {
        @Shadow @Final public ModelPart.Polygon[] polygons;
        @Unique private ModelBoxes.Shape unifiedRenderer$shape;

        @Override public ModelBoxes.Shape unifiedRenderer$shape() {
            // A box of another kind draws itself.
            if (unifiedRenderer$shape == null && ((Object) this).getClass() == ModelPart.Cube.class) unifiedRenderer$shape = ModelBoxes.Shape.of(polygons);
            return unifiedRenderer$shape;
        }
    }

    @Mixin(value = BufferBuilder.class, remap = false)
    abstract static class Builder implements VertexConsumer, ModelBoxes.Target {
        @Shadow @Final private static int MAX_VERTEX_COUNT;
        @Shadow @Final private ByteBufferBuilder buffer;
        @Shadow @Final private boolean entityFormat;
        @Shadow @Final private boolean blockFormat;
        @Shadow @Final private int vertexSize;
        @Shadow private long vertexPointer;
        @Shadow private int vertices;
        @Shadow private void ensureBuilding() { throw new AssertionError(); }
        @Shadow private void endLastVertex() { throw new AssertionError(); }

        @Override public long unifiedRenderer$entityVertices(int count) {
            return entityFormat && vertexSize == ModelBoxes.STRIDE ? unifiedRenderer$reserve(count) : 0;
        }

        @Override public long unifiedRenderer$blockVertices(int count) {
            return blockFormat && vertexSize == ModelBoxes.BLOCK_STRIDE ? unifiedRenderer$reserve(count) : 0;
        }

        @Override public void putBakedQuad(PoseStack.Pose pose, BakedQuad quad, QuadInstance instance) {
            if (!ModelBoxes.active() || !ModelBoxes.write(pose, quad, instance, this)) VertexConsumer.super.putBakedQuad(pose, quad, instance);
        }

        @Unique private long unifiedRenderer$reserve(int count) {
            if (vertices + count > MAX_VERTEX_COUNT) return 0;
            ensureBuilding();
            endLastVertex();
            long first = buffer.reserve(count * vertexSize);
            vertices += count;
            vertexPointer = first + (long) (count - 1) * vertexSize;
            return first;
        }
    }
}
