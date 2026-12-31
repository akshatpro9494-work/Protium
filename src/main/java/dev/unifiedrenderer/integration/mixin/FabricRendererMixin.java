package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.features.connected.Glow;
import dev.unifiedrenderer.integration.features.connected.OtherTint;
import dev.unifiedrenderer.integration.scene.FabricQuad;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import dev.unifiedrenderer.integration.scene.TerrainBlockColorPolicy;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.Consumer;

/**
 * Reads the terrain that Fabric's renderer builds. Nothing here applies without Fabric API, and a version that differs costs the
 * native frame, not the game: a section with faces that were not read fails its comparison with the built mesh.
 */
@Pseudo
@Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.IndigoRenderer", remap = false)
abstract class FabricRendererMixin {
    @ModifyVariable(method = "quadEmitter", at = @At("HEAD"), argsOnly = true, require = 0)
    private Consumer<Object> unifiedRenderer$readTerrain(Consumer<Object> output) {
        return SceneTerrainInputs.fabricOutput(output);
    }

    @Pseudo
    @Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.mesh.QuadViewImpl", remap = false)
    abstract static class Quad implements FabricQuad { }

    @Pseudo
    @Mixin(targets = "net.fabricmc.fabric.impl.client.indigo.renderer.render.AltModelBlockRendererImpl", remap = false)
    abstract static class Blocks {
        @Shadow @Final private BlockColors blockColors;
        @Shadow private BlockState blockState;

        /** The face as the model gave it: before light, tint and its place in the section. */
        @Inject(method = "shadeQuad", at = @At("HEAD"), require = 0)
        private void unifiedRenderer$modelFace(@Coerce Object quad, boolean ambientOcclusion, boolean emissive, boolean vanillaShade,
                                               CallbackInfo callback) {
            SceneTerrainInputs.fabricFace((FabricQuad) quad, ambientOcclusion, emissive, !vanillaShade,
                    ((TerrainBlockColorPolicy) (Object) blockColors).unifiedRenderer$tintProviderOverridden(blockState.getBlock()));
        }

        /** What glows has no shade. */
        @ModifyVariable(method = "shadeQuad", at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 0)
        private boolean unifiedRenderer$withoutShade(boolean ambientOcclusion, @Coerce Object quad, boolean same, boolean emissive, boolean vanillaShade) {
            return ambientOcclusion && !(Glow.any() && emissive && ((FabricQuad) quad).shadeDirectionOverride() == Direction.UP);
        }

        @Inject(method = "getTintColor", at = @At("HEAD"), cancellable = true, require = 0)
        private void unifiedRenderer$otherTint(BlockAndTintGetter world, BlockState state, BlockPos position, int index, CallbackInfoReturnable<Integer> callback) {
            if (index < OtherTint.FIRST) return;
            int color = OtherTint.color(blockColors, world, position, index);
            SceneTerrainInputs.blockTint(color);
            callback.setReturnValue(color);
        }

        @Inject(method = "getTintColor", at = @At("RETURN"), require = 0)
        private void unifiedRenderer$tint(CallbackInfoReturnable<Integer> callback) {
            SceneTerrainInputs.blockTint(callback.getReturnValueI());
        }
    }
}
