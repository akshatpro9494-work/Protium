package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import dev.unifiedrenderer.integration.scene.*;
import net.minecraft.client.renderer.chunk.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value=CompiledSectionMesh.class,remap=false)
abstract class CompiledSectionMeshMixin implements TerrainMeshOwner {
    @Unique private SceneTerrainInputs.MeshBinding unifiedRenderer$inputs;
    @Inject(method="<init>",at=@At("RETURN"),require=1)
    private void unifiedRenderer$ownInputs(CallbackInfo callback,@Local(argsOnly=true) SectionCompiler.Results results){
        var packet=((TerrainResultsOwner)(Object)results).unifiedRenderer$takeTerrainInputs();
        if(packet!=null)unifiedRenderer$inputs=new SceneTerrainInputs.MeshBinding((CompiledSectionMesh)(Object)this,packet);
    }
    @Override public SceneTerrainInputs.MeshBinding unifiedRenderer$terrainInputs(){return unifiedRenderer$inputs;}
    @Inject(method="close()V",at=@At("HEAD"),require=1)
    private void unifiedRenderer$closeInputs(CallbackInfo callback){if(unifiedRenderer$inputs!=null)unifiedRenderer$inputs.close();}
}
