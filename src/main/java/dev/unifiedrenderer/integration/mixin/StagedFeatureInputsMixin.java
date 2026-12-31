package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.PreparedRenderType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value = StagedVertexBuffer.class, remap = false)
abstract class StagedFeatureInputsMixin {
    @org.spongepowered.asm.mixin.Shadow @org.spongepowered.asm.mixin.Final private java.util.List<StagedVertexBuffer.Draw> draws;
    @org.spongepowered.asm.mixin.Shadow private com.mojang.renderpearl.api.buffers.GpuBuffer currentVertexBuffer;

    @Inject(method = "upload", at = @At("RETURN"))
    private void unifiedRenderer$uploaded(CallbackInfo callback) { GameFeatureInputs.uploaded(draws, currentVertexBuffer); }

    @Mixin(targets = "net.minecraft.client.renderer.feature.FeatureRenderDispatcher$PreparedGroup", remap = false)
    abstract static class ExecutionGroup {
        @Inject(method = "prepare", at = @At("HEAD"))
        private void unifiedRenderer$enterPreparation(CallbackInfo callback) {
            GameFeatureInputs.enterPreparedGroup(this);
        }

        @Inject(method = "prepare", at = @At("RETURN"))
        private void unifiedRenderer$leavePreparation(CallbackInfo callback) {
            GameFeatureInputs.leavePreparedGroup();
        }
    }

    @Inject(method = "getVertexBuilder", at = @At("RETURN"))
    private void unifiedRenderer$nativeBuilder(StagedVertexBuffer.Draw draw, CallbackInfoReturnable<VertexConsumer> callback) {
        if (GameFeatureInputs.capturing()) {
            GameFeatureInputs.builder(draw, ((DrawState) draw).unifiedRenderer$featureVertexCount(),
                    (BufferBuilder) callback.getReturnValue());
        }
    }

    @Mixin(value = StagedVertexBuffer.Draw.class, remap = false)
    public interface DrawState extends GameFeatureInputs.StagedDraw {
        @Override @Accessor("vertexCount") int unifiedRenderer$featureVertexCount();
        @Override @Accessor("format") VertexFormat unifiedRenderer$featureFormat();
        @Override @Accessor("vertexOffset") int unifiedRenderer$featureVertexOffset();
        @Override @Accessor("quadSorting") com.mojang.blaze3d.vertex.VertexSorting unifiedRenderer$featureSorting();
    }

    @Mixin(value = StagedVertexBuffer.Draw.class, remap = false)
    abstract static class OpaqueDraw {
        @Inject(method = "append", at = @At("HEAD"))
        private void unifiedRenderer$retainOpaqueVertices(MeshData mesh, CallbackInfo callback) {
            var draw = (StagedVertexBuffer.Draw) (Object) this;
            GameFeatureInputs.retainOpaqueVertices(draw, ((DrawState) draw).unifiedRenderer$featureVertexCount(), mesh);
        }
    }

    @Mixin(value = BufferBuilder.class, remap = false)
    public interface BuilderState extends GameFeatureInputs.BuilderVertices {
        @Override @Accessor("vertices") int unifiedRenderer$featureVertexCount();
    }

    @Mixin(targets = "net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer$Group", remap = false)
    abstract static class PreparedGroup {
        @Accessor("draws") abstract java.util.List<StagedVertexBuffer.Draw> unifiedRenderer$draws();
        @Accessor("drawRenderTypes") abstract java.util.List<PreparedRenderType> unifiedRenderer$drawRenderTypes();

        @Redirect(method = "getVertexBuilder", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/StagedVertexBuffer;getVertexBuilder(Lnet/minecraft/client/renderer/StagedVertexBuffer$Draw;)Lcom/mojang/blaze3d/vertex/VertexConsumer;"))
        private VertexConsumer unifiedRenderer$associatePreparedType(StagedVertexBuffer staged, StagedVertexBuffer.Draw draw) {
            if (!GameFeatureInputs.capturingOpaqueBlocks()) return staged.getVertexBuilder(draw);
            var draws = unifiedRenderer$draws();
            int index = draws.getLast() == draw ? draws.size() - 1 : draws.indexOf(draw);
            GameFeatureInputs.enterShadowBuilder(unifiedRenderer$drawRenderTypes().get(index));
            try { return staged.getVertexBuilder(draw); }
            finally { GameFeatureInputs.exitShadowBuilder(); }
        }
    }
}
