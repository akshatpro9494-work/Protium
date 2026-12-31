package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value=SectionRenderDispatcher.RenderSection.class,remap=false)
abstract class RenderSectionTerrainMixin {
    @Shadow @Final SectionRenderDispatcher this$0;
    @Inject(method="setSectionMesh(Lnet/minecraft/client/renderer/chunk/SectionMesh;)Lnet/minecraft/client/renderer/chunk/SectionMesh;",at=@At("RETURN"),require=1)
    private void unifiedRenderer$published(SectionMesh mesh,CallbackInfoReturnable<SectionMesh> callback){
        var section=(SectionRenderDispatcher.RenderSection)(Object)this;
        SceneTerrainInputs.published(mesh,this$0,section.getRenderOrigin());
    }
}
