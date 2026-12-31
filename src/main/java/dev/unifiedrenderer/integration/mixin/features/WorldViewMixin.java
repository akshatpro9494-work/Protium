package dev.unifiedrenderer.integration.mixin.features;

import dev.unifiedrenderer.game.WorldState;
import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import dev.unifiedrenderer.integration.far.FarTerrain;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.WorldView;
import dev.unifiedrenderer.settings.Setting;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.client.particle.TerrainParticle;
import net.minecraft.client.renderer.SkyRenderer;
import net.minecraft.client.renderer.WeatherEffectRenderer;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.fog.FogRenderer;
import net.minecraft.client.renderer.state.level.SkyRenderState;
import net.minecraft.client.renderer.state.level.WeatherRenderState;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.core.particles.ParticleOptions;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Leaves out what the player does not want to see of the world, before anything is made ready for drawing. */
@Mixin(value = SkyRenderer.class, remap = false)
abstract class WorldViewMixin {
    @Inject(method = "extractRenderState", at = @At("TAIL"))
    private void unifiedRenderer$sky(ClientLevel level, float partialTick, Camera camera, SkyRenderState state, CallbackInfo callback) {
        if (!Features.ACTIVE || Features.packDraws()) return;
        if (!Setting.SKY.on()) state.skybox = DimensionType.Skybox.NONE;
        if (!Setting.STARS.on()) state.starBrightness = 0;
        if (!Setting.SUN.on()) WorldState.noSunrise(state);
    }

    @Inject(method = "renderSun", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$sun(CallbackInfo callback) { if (Features.hidesWithoutPack(Setting.SUN)) callback.cancel(); }

    @Inject(method = "renderMoon", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$moon(CallbackInfo callback) { if (Features.hidesWithoutPack(Setting.MOON)) callback.cancel(); }

    @Mixin(value = WeatherEffectRenderer.class, remap = false)
    abstract static class Weather {
        /** Without intensity the game looks for no columns, as in dry weather. */
        @Inject(method = "extractRenderState", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$dry(ClientLevel level, float partialTick, Vec3 camera, WeatherRenderState state, CallbackInfo callback) {
            if (!Features.hides(Setting.WEATHER)) return;
            state.reset();
            callback.cancel();
        }
    }

    @Mixin(value = FogRenderer.class, remap = false)
    abstract static class Fog {
        @ModifyReturnValue(method = "setupFog", at = @At("RETURN"))
        private FogData unifiedRenderer$clear(FogData fog, Camera camera, int distance, DeltaTracker delta, float darkness, ClientLevel level) {
            if (WorldState.around(camera) == FogType.NONE) FarTerrain.fog(fog);
            if (Features.ACTIVE && (!Setting.DISTANCE_FOG.on() || !Setting.WORLD_FOG.on()) && !Features.packDraws()) WorldView.clear(fog, camera);
            return fog;
        }
    }

    @Mixin(value = ParticleEngine.class, remap = false)
    abstract static class Particles {
        @Inject(method = "createParticle", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$kind(ParticleOptions options, double x, double y, double z, double dx, double dy, double dz, CallbackInfoReturnable<Particle> callback) {
            if (WorldView.hides(options.getType())) callback.setReturnValue(null);
        }

        /** The pieces of a broken block come without their kind. */
        @Inject(method = "add", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$pieces(Particle particle, CallbackInfo callback) {
            if (particle instanceof TerrainParticle && WorldView.hidesPieces()) callback.cancel();
        }
    }

    @Mixin(value = SpriteContents.class, remap = false)
    abstract static class Sprites {
        @Shadow @Final private Identifier name;

        @Inject(method = "createAnimationState", at = @At("RETURN"))
        private void unifiedRenderer$named(CallbackInfoReturnable<SpriteContents.AnimationState> callback) {
            if (Features.ACTIVE && callback.getReturnValue() instanceof WorldView.Moving moving) moving.unifiedRenderer$name(name.toString());
        }
    }

    @Mixin(value = SpriteContents.AnimationState.class, remap = false)
    abstract static class Moving implements WorldView.Moving {
        @Shadow private boolean isDirty;
        @Unique private String unifiedRenderer$name;

        @Override public void unifiedRenderer$name(String name) {
            unifiedRenderer$name = name;
            WorldView.moves(name);
        }

        /** It stays at the picture it has. */
        @Inject(method = "tick", at = @At("HEAD"), cancellable = true)
        private void unifiedRenderer$still(CallbackInfo callback) {
            if (unifiedRenderer$name == null || !WorldView.still(unifiedRenderer$name)) return;
            isDirty = false;
            callback.cancel();
        }

        @ModifyReturnValue(method = "needsToDraw", at = @At("RETURN"))
        private boolean unifiedRenderer$drawn(boolean needed) { return needed && (isDirty || unifiedRenderer$name == null || !WorldView.still(unifiedRenderer$name)); }
    }
}
