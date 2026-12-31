package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.features.connected.OtherTint;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import dev.unifiedrenderer.integration.scene.TerrainBlockColorPolicy;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.*;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelPart;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import java.util.List;

/** Copies provenance at the actual part/tint producer; the game's values and control flow are unchanged. */
@Mixin(value=ModelBlockRenderer.class,remap=false)
abstract class ModelTerrainInputsMixin {
    @Shadow @Final private BlockColors blockColors;
    @Redirect(method={"tesselateAmbientOcclusion","tesselateFlat"},at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/block/dispatch/BlockStateModelPart;getQuads(Lnet/minecraft/core/Direction;)Ljava/util/List;"),require=4)
    private List<BakedQuad> unifiedRenderer$actualModelPart(BlockStateModelPart part,Direction face){
        var quads=part.getQuads(face);SceneTerrainInputs.modelPart(part.useAmbientOcclusion(),face);return quads;
    }
    @Inject(method="putQuadWithTint",at=@At("HEAD"),require=1)
    private void unifiedRenderer$beginTint(BlockQuadOutput output,float x,float y,float z,BlockAndTintGetter world,BlockState state,BlockPos position,BakedQuad quad,CallbackInfo callback){
        int tint=quad.materialInfo().tintIndex();
        SceneTerrainInputs.beginBlockTint(tint,tint>=OtherTint.FIRST||((TerrainBlockColorPolicy)(Object)blockColors).unifiedRenderer$tintProviderOverridden(state.getBlock()));
    }
    @Inject(method="getTintColor",at=@At("RETURN"),require=1)
    private void unifiedRenderer$actualTint(BlockAndTintGetter world,BlockState state,BlockPos position,int index,CallbackInfoReturnable<Integer> callback){
        SceneTerrainInputs.blockTint(callback.getReturnValueI());
    }
}
