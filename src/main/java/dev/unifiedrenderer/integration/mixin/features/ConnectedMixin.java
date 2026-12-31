package dev.unifiedrenderer.integration.mixin.features;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Multimap;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.blaze3d.vertex.QuadInstance;
import dev.unifiedrenderer.integration.features.connected.ConnectedTextures;
import dev.unifiedrenderer.integration.features.connected.Glow;
import dev.unifiedrenderer.integration.features.connected.OtherTint;
import dev.unifiedrenderer.integration.features.connected.Rules;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockQuadOutput;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.ModelBlockRenderer;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.atlas.SpriteSource;
import net.minecraft.client.renderer.texture.atlas.SpriteSourceList;
import net.minecraft.client.resources.model.geometry.BakedQuad;
import net.minecraft.client.resources.model.geometry.QuadCollection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/** Where connected and glowing textures meet the game: the block atlas, the models and the terrain sections. */
@Mixin(value = SectionCompiler.class, remap = false)
abstract class ConnectedMixin {
    @Shadow @Final private BlockStateModelSet blockModelSet;

    @ModifyArg(method = "compile", index = 7, at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/block/ModelBlockRenderer;tesselateBlock(Lnet/minecraft/client/renderer/block/BlockQuadOutput;FFFLnet/minecraft/client/renderer/block/BlockAndTintGetter;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;J)V"))
    private BlockStateModel unifiedRenderer$connect(BlockQuadOutput output, float x, float y, float z, BlockAndTintGetter world, BlockPos position, BlockState state, BlockStateModel model, long seed) {
        return ConnectedTextures.model(blockModelSet, model, world, position, state);
    }

    @Inject(method = "compile", at = @At("RETURN"))
    private void unifiedRenderer$built(CallbackInfoReturnable<?> callback) { ConnectedTextures.done(blockModelSet); }

    @Mixin(value = BlockStateModelSet.class, remap = false)
    abstract static class Models implements ConnectedTextures.Models {
        @Unique private final Rules unifiedRenderer$rules = ConnectedTextures.latest();

        @Override public Rules unifiedRenderer$rules() { return unifiedRenderer$rules; }
    }

    @Mixin(value = SpriteSourceList.class, remap = false)
    interface Sources {
        @Accessor("sources") List<SpriteSource> unifiedRenderer$sources();
    }

    @Mixin(value = SpriteSourceList.class, remap = false)
    abstract static class Atlas {
        @ModifyReturnValue(method = "load", at = @At("RETURN"))
        private static SpriteSourceList unifiedRenderer$tiles(SpriteSourceList list, @com.llamalad7.mixinextras.sugar.Local(argsOnly = true) Identifier atlas) {
            if (atlas.equals(Identifier.withDefaultNamespace("blocks"))) ((Sources) list).unifiedRenderer$sources().add(ConnectedTextures.tiles());
            return list;
        }
    }

    @Mixin(value = SpriteLoader.class, remap = false)
    abstract static class Stitched {
        @Shadow @Final private Identifier location;

        @Inject(method = "stitch", at = @At("RETURN"))
        private void unifiedRenderer$stitched(CallbackInfoReturnable<SpriteLoader.Preparations> callback) {
            ConnectedTextures.stitched(location, callback.getReturnValue().regions());
        }
    }

    @Mixin(value = TextureAtlasSprite.class, remap = false)
    abstract static class Sprite implements Glow.Sprite {
        @Unique private TextureAtlasSprite unifiedRenderer$glow;
        @Unique private boolean unifiedRenderer$glows;

        @Override public TextureAtlasSprite unifiedRenderer$glow() { return unifiedRenderer$glow; }
        @Override public void unifiedRenderer$glow(TextureAtlasSprite glow) { unifiedRenderer$glow = glow; }
        @Override public boolean unifiedRenderer$glows() { return unifiedRenderer$glows; }
        @Override public void unifiedRenderer$glows(boolean glows) { unifiedRenderer$glows = glows; }
    }

    @Mixin(value = QuadCollection.Builder.class, remap = false)
    abstract static class Quads {
        @Shadow @Final private ImmutableList.Builder<BakedQuad> unculledFaces;
        @Shadow @Final private Multimap<Direction, BakedQuad> culledFaces;

        @Inject(method = "addCulledFace", at = @At("RETURN"))
        private void unifiedRenderer$glow(Direction side, BakedQuad quad, CallbackInfoReturnable<QuadCollection.Builder> callback) {
            var glow = Glow.over(quad);
            if (glow != null) culledFaces.put(side, glow);
        }

        @Inject(method = "addUnculledFace", at = @At("RETURN"))
        private void unifiedRenderer$glow(BakedQuad quad, CallbackInfoReturnable<QuadCollection.Builder> callback) {
            var glow = Glow.over(quad);
            if (glow != null) unculledFaces.add(glow);
        }
    }

    @Mixin(value = ModelBlockRenderer.class, remap = false)
    abstract static class Faces {
        @Shadow @Final private QuadInstance quadInstance;
        @Shadow @Final private BlockColors blockColors;

        @Inject(method = "putQuadWithTint", at = @At("HEAD"))
        private void unifiedRenderer$withoutShade(BlockQuadOutput output, float x, float y, float z, BlockAndTintGetter world, BlockState state, BlockPos position, BakedQuad quad, CallbackInfo callback) {
            if (Glow.any() && Glow.glows(quad)) quadInstance.setColor(-1);
        }

        @Inject(method = "getTintColor", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$otherTint(BlockAndTintGetter world, BlockState state, BlockPos position, int index, CallbackInfoReturnable<Integer> callback) {
            if (index < OtherTint.FIRST) return;
            int color = OtherTint.color(blockColors, world, position, index);
            SceneTerrainInputs.blockTint(color);
            callback.setReturnValue(color);
        }
    }
}
