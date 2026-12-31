package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import dev.unifiedrenderer.integration.scene.TerrainResultsOwner;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.concurrent.atomic.AtomicReference;

@Mixin(value=SectionCompiler.Results.class,remap=false)
abstract class SectionCompilerResultsMixin implements TerrainResultsOwner {
    @Unique private final AtomicReference<SceneTerrainInputs.CapturedMesh> unifiedRenderer$packet=new AtomicReference<>();
    @Override public void unifiedRenderer$attachTerrainInputs(SceneTerrainInputs.CapturedMesh packet){
        if(!unifiedRenderer$packet.compareAndSet(null,packet))throw new IllegalStateException("Terrain results already own a capture");
    }
    @Override public SceneTerrainInputs.CapturedMesh unifiedRenderer$takeTerrainInputs(){return unifiedRenderer$packet.getAndSet(null);}
    @Inject(method="release()V",at=@At("HEAD"),require=1)
    private void unifiedRenderer$releaseInputs(CallbackInfo callback){
        var packet=unifiedRenderer$takeTerrainInputs();if(packet!=null)packet.close();
    }
}
