package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.unifiedrenderer.integration.plain.PlainMesh;
import dev.unifiedrenderer.integration.plain.PlainPipelines;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import net.minecraft.client.renderer.ShaderDefines;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.extract.LevelExtractor;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.ByteBuffer;
import java.util.Map;
import java.util.Optional;

/** Small terrain vertices for as long as no shader pack is selected; see {@link PlainTerrain}. */
@Mixin(value = SectionCompiler.Results.class, remap = false)
abstract class PlainTerrainMixin implements PlainMesh.Owner {
    @Unique private PlainMesh unifiedRenderer$plain;
    @Override public void unifiedRenderer$plain(PlainMesh mesh) { unifiedRenderer$plain = mesh; }
    @Override public PlainMesh unifiedRenderer$plain() { return unifiedRenderer$plain; }

    @Mixin(value = CompiledSectionMesh.class, remap = false)
    abstract static class Mesh implements PlainMesh.Owner {
        @Unique private PlainMesh unifiedRenderer$plain;
        @Override public void unifiedRenderer$plain(PlainMesh mesh) { unifiedRenderer$plain = mesh; }
        @Override public PlainMesh unifiedRenderer$plain() { return unifiedRenderer$plain; }

        @Inject(method = "<init>", at = @At("RETURN"), require = 1)
        private void unifiedRenderer$takePlain(CallbackInfo callback, @Local(argsOnly = true) SectionCompiler.Results results) {
            unifiedRenderer$plain = ((PlainMesh.Owner) (Object) results).unifiedRenderer$plain();
        }

        @Inject(method = "close", at = @At("HEAD"), require = 1)
        private void unifiedRenderer$gone(CallbackInfo callback) {
            if (unifiedRenderer$plain != null) PlainTerrain.gone(unifiedRenderer$plain);
        }
    }

    @Mixin(targets = "net.minecraft.client.renderer.chunk.SectionRenderDispatcher$RenderSection$CompileTask", remap = false)
    abstract static class Task {
        @WrapOperation(method = "doTask", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;addSectionBuffersToUberBuffer(Lnet/minecraft/client/renderer/chunk/ChunkSectionLayer;Lnet/minecraft/client/renderer/chunk/CompiledSectionMesh;Ljava/nio/ByteBuffer;Ljava/nio/ByteBuffer;)Z"), require = 1)
        private boolean unifiedRenderer$storeSmall(SectionRenderDispatcher.RenderSection section, ChunkSectionLayer layer, CompiledSectionMesh mesh,
                ByteBuffer vertices, ByteBuffer indices, Operation<Boolean> original) {
            var plain = ((PlainMesh.Owner) mesh).unifiedRenderer$plain();
            return original.call(section, layer, mesh, plain == null ? vertices : plain.vertices(layer), indices);
        }
    }

    @Mixin(value = SectionRenderDispatcher.RenderSection.class, remap = false)
    abstract static class Section implements PlainTerrain.Section {
        @Shadow(aliases = "this$0") @Final SectionRenderDispatcher this$0;

        @Inject(method = "vertexBufferUploadCallback", at = @At("HEAD"), require = 1)
        private void unifiedRenderer$verticesPlaced(CompiledSectionMesh mesh, ChunkSectionLayer layer, CallbackInfo callback) { unifiedRenderer$placed(mesh, layer); }

        @Inject(method = "indexBufferUploadCallback", at = @At("HEAD"), require = 1)
        private void unifiedRenderer$indicesPlaced(CompiledSectionMesh mesh, ChunkSectionLayer layer, boolean sortedAgain, CallbackInfo callback) { unifiedRenderer$placed(mesh, layer); }

        @Unique private void unifiedRenderer$placed(CompiledSectionMesh mesh, ChunkSectionLayer layer) {
            var plain = ((PlainMesh.Owner) mesh).unifiedRenderer$plain();
            if (plain != null) PlainTerrain.placed((SectionRenderDispatcher.RenderSection) (Object) this, plain, layer, this$0.getRenderSectionSlice(mesh, layer));
        }

        // What the frame asks of every visible section, kept in the section itself. The old mesh goes only after this.
        @Unique private int unifiedRenderer$place = -1;
        @Unique private boolean unifiedRenderer$blockEntities;
        @Override public int unifiedRenderer$place() { return unifiedRenderer$place; }
        @Override public boolean unifiedRenderer$blockEntities() { return unifiedRenderer$blockEntities; }

        @Inject(method = "setSectionMesh", at = @At("HEAD"), require = 1)
        private void unifiedRenderer$newMesh(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> callback) {
            unifiedRenderer$place = mesh instanceof PlainMesh.Owner owner && owner.unifiedRenderer$plain() != null ? owner.unifiedRenderer$plain().place() : -1;
            unifiedRenderer$blockEntities = !mesh.getRenderableBlockEntities().isEmpty();
        }

        @Inject(method = "reset", at = @At("HEAD"), require = 1)
        private void unifiedRenderer$noMesh(CallbackInfo callback) {
            unifiedRenderer$place = -1;
            unifiedRenderer$blockEntities = false;
        }
    }

    /** The game asks each visible section for its block entities; most have none, and the section itself knows. */
    @Mixin(value = LevelExtractor.class, remap = false)
    abstract static class BlockEntities {
        @WrapOperation(method = "extractVisibleBlockEntities", at = @At(value = "INVOKE",
                target = "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection;getSectionMesh()Lnet/minecraft/client/renderer/chunk/SectionMesh;"), require = 1)
        private SectionMesh unifiedRenderer$withBlockEntities(SectionRenderDispatcher.RenderSection section, Operation<SectionMesh> original) {
            return PlainTerrain.active() && !((PlainTerrain.Section) section).unifiedRenderer$blockEntities() ? CompiledSectionMesh.EMPTY : original.call(section);
        }
    }

    @Mixin(value = RenderPipeline.Builder.class, remap = false)
    abstract static class Defines implements PlainPipelines.DefineAccess {
        @Shadow private Optional<ShaderDefines.Builder> definesBuilder;
        @Override public void unifiedRenderer$define(Map<String, String> values) {
            if (values.isEmpty()) return;
            if (definesBuilder.isEmpty()) definesBuilder = Optional.of(ShaderDefines.builder());
            values.forEach(definesBuilder.get()::define);
        }
    }
}
