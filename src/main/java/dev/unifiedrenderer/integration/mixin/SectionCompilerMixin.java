package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import net.minecraft.client.renderer.block.*;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(value=SectionCompiler.class,remap=false)
abstract class SectionCompilerMixin {
    @Shadow @Final private boolean cutoutLeaves;
    @Shadow @Final private boolean ambientOcclusion;
    /** Where the pack puts the block being tesselated on this compile thread, if it names it. */
    private static final ThreadLocal<ChunkSectionLayer> unifiedRenderer$layer=new ThreadLocal<>();
    private static final String unifiedRenderer$TESSELATE="Lnet/minecraft/client/renderer/block/ModelBlockRenderer;tesselateBlock(Lnet/minecraft/client/renderer/block/BlockQuadOutput;FFFLnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;J)V";
    /**
     * Not redirected: Fabric API redirects this call to its own renderer, whose faces come in through FabricRendererMixin.
     * Not wrapped either: this runs for every block of the world, and a wrapped call puts its arguments into objects.
     */
    @ModifyArg(method="compile",at=@At(value="INVOKE",target=unifiedRenderer$TESSELATE),index=0,require=1)
    private BlockQuadOutput unifiedRenderer$captureBlock(BlockQuadOutput output,float x,float y,float z,
            BlockAndTintGetter world,BlockPos position,BlockState state,BlockStateModel model,long seed){
        boolean opaque=ModelBlockRenderer.forceOpaque(cutoutLeaves,state);
        var layer=opaque?null:SceneInputSession.layerOverride(state.getBlock());
        // Also replaces what a block that failed has left.
        if(unifiedRenderer$layer.get()!=layer)unifiedRenderer$layer.set(layer);
        return SceneTerrainInputs.enabled()?SceneTerrainInputs.blockOutput(output,world,position,state,opaque,layer,ambientOcclusion):output;
    }
    @Inject(method="compile",at=@At(value="INVOKE",target=unifiedRenderer$TESSELATE,shift=At.Shift.AFTER),require=1)
    private void unifiedRenderer$endBlock(CallbackInfoReturnable<?> result){
        SceneTerrainInputs.endBlock();
        if(unifiedRenderer$layer.get()!=null)unifiedRenderer$layer.remove();
    }
    /** block.properties layer.* moves every quad of a named block to that layer, as Iris does when meshing. */
    @ModifyVariable(method="getOrBeginLayer",at=@At("HEAD"),argsOnly=true,require=1)
    private ChunkSectionLayer unifiedRenderer$packLayer(ChunkSectionLayer layer){
        var named=unifiedRenderer$layer.get();
        return named!=null?named:layer;
    }
    @Redirect(method="compile",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/block/FluidRenderer;tesselate(Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/client/renderer/block/FluidRenderer$Output;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/world/level/material/FluidState;)V"),require=1)
    private void unifiedRenderer$captureFluid(FluidRenderer renderer,BlockAndTintGetter world,BlockPos position,
            FluidRenderer.Output output,BlockState block,FluidState fluid){
        SceneTerrainInputs.fluid(renderer,world,position,output,block,fluid,ambientOcclusion);
    }
}
