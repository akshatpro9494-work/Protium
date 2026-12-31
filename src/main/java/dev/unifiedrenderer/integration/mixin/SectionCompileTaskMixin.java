package dev.unifiedrenderer.integration.mixin;

import com.mojang.blaze3d.vertex.VertexSorting;
import dev.unifiedrenderer.integration.RenderMode;
import dev.unifiedrenderer.integration.WorkerPriority;
import dev.unifiedrenderer.integration.plain.PlainMesh;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import net.minecraft.client.renderer.SectionBufferBuilderPack;
import net.minecraft.client.renderer.chunk.RenderSectionRegion;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.SectionPos;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A try/finally scope around the verified actual terrain compiler invocation, and the end of the copied blocks after it. */
@Mixin(targets="net.minecraft.client.renderer.chunk.SectionRenderDispatcher$RenderSection$CompileTask",remap=false)
abstract class SectionCompileTaskMixin {
    @Shadow @Final @Mutable private RenderSectionRegion region;

    @Redirect(method="doTask(Lnet/minecraft/client/renderer/SectionBufferBuilderPack;)Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$SectionTask$SectionTaskResult;",
            at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/chunk/SectionCompiler;compile(Lnet/minecraft/core/SectionPos;Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;Lcom/mojang/blaze3d/vertex/VertexSorting;Lnet/minecraft/client/renderer/SectionBufferBuilderPack;)Lnet/minecraft/client/renderer/chunk/SectionCompiler$Results;"),require=1)
    private SectionCompiler.Results unifiedRenderer$captureTerrain(SectionCompiler compiler,SectionPos section,
            RenderSectionRegion region,VertexSorting sorting,SectionBufferBuilderPack buffers){
        WorkerPriority.giveWay();
        var results=SceneTerrainInputs.compile(compiler,section,region,sorting,buffers);
        ((PlainMesh.Owner)(Object)results).unifiedRenderer$plain(PlainTerrain.pack(results));
        return results;
    }

    /**
     * The game never lets go of these copies: each section keeps its last task, and at 32 chunks that adds up to 450 MB nobody
     * reads again. A task that fails may run once more, but then it does not return.
     */
    @Inject(method="doTask(Lnet/minecraft/client/renderer/SectionBufferBuilderPack;)Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher$RenderSection$SectionTask$SectionTaskResult;",at=@At("RETURN"),require=1)
    private void unifiedRenderer$dropCopies(CallbackInfoReturnable<?> callback){
        if(RenderMode.CURRENT.rendersNatively())region=null;
    }
}
