package dev.unifiedrenderer.integration.mixin;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.unifiedrenderer.integration.VanillaWorldDraws;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.integration.scene.RouteCounters;
import net.minecraft.client.renderer.DynamicGpuData;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import net.minecraft.client.renderer.rendertype.RenderType;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(value = PreparedRenderType.class, remap = false)
abstract class PreparedFeatureDrawMixin {
    @Redirect(method = "draw", at = @At(value = "INVOKE",
            target = "Lcom/mojang/renderpearl/api/commands/RenderPass;drawIndexed(IIIII)V"))
    private void unifiedRenderer$observeIndexedDraw(RenderPass pass, int indexCount, int instances, int firstIndex,
            int baseVertex, int firstInstance, StagedVertexBuffer.ExecuteInfo info, RenderPass samePass,
            RenderPipeline pipeline) {
        pass.drawIndexed(indexCount, instances, firstIndex, baseVertex, firstInstance);
        if (VanillaWorldDraws.overlaying()) RouteCounters.drawn(pipeline);
    }

    @Mixin(value = RenderType.class, remap = false)
    abstract static class Transform {
        @Redirect(method = "writeDynamicTransforms", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/DynamicGpuData;writeTransform(Lorg/joml/Matrix4f;Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
        private GpuBufferSlice unifiedRenderer$observeNativeTransform(DynamicGpuData gpu, Matrix4f modelView,
                Matrix4f textureMatrix) {
            GpuBufferSlice slice = gpu.writeTransform(modelView, textureMatrix);
            GameFeatureInputs.transform(slice, modelView, textureMatrix);
            return slice;
        }
    }
}
