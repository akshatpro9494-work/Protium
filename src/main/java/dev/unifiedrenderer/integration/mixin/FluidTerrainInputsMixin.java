package dev.unifiedrenderer.integration.mixin;

import org.joml.Vector3fc;
import net.minecraft.core.Direction;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import net.minecraft.client.renderer.block.FluidRenderer;
import net.minecraft.client.renderer.block.FluidModel;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.sprite.Material;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(value=FluidRenderer.class,remap=false)
abstract class FluidTerrainInputsMixin {
    // The corners themselves come from the output, see Models.fluid.
    @Inject(method="addFace",at=@At("HEAD"),require=1)
    private void unifiedRenderer$beginFace(ChunkSectionLayer layer,FluidRenderer.Output output,float x,float y,float z,Vector3fc p0,float u0,float v0,
            Vector3fc p1,float u1,float v1,Vector3fc p2,float u2,float v2,Vector3fc p3,float u3,float v3,int color,int shade,int light,Direction side,boolean doubleSided,CallbackInfo callback){
        if(SceneTerrainInputs.enabled())SceneTerrainInputs.beginFluidFace(new float[]{x+p0.x(),x+p1.x(),x+p2.x(),x+p3.x()},new float[]{y+p0.y(),y+p1.y(),y+p2.y(),y+p3.y()},
                new float[]{z+p0.z(),z+p1.z(),z+p2.z(),z+p3.z()},doubleSided);
    }
    @Inject(method="addFace",at=@At("RETURN"),require=1)
    private void unifiedRenderer$endFace(ChunkSectionLayer layer,FluidRenderer.Output output,float x,float y,float z,Vector3fc p0,float u0,float v0,
            Vector3fc p1,float u1,float v1,Vector3fc p2,float u2,float v2,Vector3fc p3,float u3,float v3,int color,int shade,int light,Direction side,boolean doubleSided,CallbackInfo callback){ SceneTerrainInputs.endFluidFace(); }
    @Redirect(method="tesselate",at=@At(value="INVOKE",target="Lnet/minecraft/client/renderer/block/FluidModel;tintSource()Lnet/minecraft/client/color/block/BlockTintSource;"),require=2)
    private BlockTintSource unifiedRenderer$fluidTintSource(FluidModel model){
        var source=model.tintSource();SceneTerrainInputs.fluidTintSource(source!=null);return source;
    }
    @Redirect(method="tesselate",at=@At(value="INVOKE",target="Lnet/minecraft/client/color/block/BlockTintSource;colorInWorld(Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;)I"),require=1)
    private int unifiedRenderer$actualFluidTint(BlockTintSource source,BlockState state,BlockAndTintGetter world,BlockPos position){
        int color=source.colorInWorld(state,world,position);SceneTerrainInputs.fluidTint(color);return color;
    }
    @Redirect(method="tesselate",at=@At(value="INVOKE",target="Lnet/minecraft/client/resources/model/sprite/Material$Baked;sprite()Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;"),require=1)
    private TextureAtlasSprite unifiedRenderer$actualFluidSprite(Material.Baked material){
        var sprite=material.sprite();SceneTerrainInputs.fluidSprite(sprite);return sprite;
    }
}
