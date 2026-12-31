package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.integration.plain.AmbientParticles;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.attribute.EnvironmentAttribute;
import net.minecraft.world.attribute.EnvironmentAttributeLayer;
import net.minecraft.world.attribute.EnvironmentAttributeSystem;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Constant;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyConstant;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Map;

/** See {@link AmbientParticles}. */
@Mixin(value = ClientLevel.class, remap = false)
abstract class AmbientParticlesMixin {
    @Unique private boolean unifiedRenderer$noAmbientParticles;

    @Shadow private Block getMarkerParticleTarget() { throw new AssertionError(); }

    @Inject(method = "animateTick(III)V", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$look(int x, int y, int z, CallbackInfo callback) {
        unifiedRenderer$noAmbientParticles = PlainTerrain.active() && AmbientParticles.noneAround((ClientLevel) (Object) this, x, y, z);
    }

    @Inject(method = "animateTick(III)V", at = @At("RETURN"), require = 1)
    private void unifiedRenderer$looked(CallbackInfo callback) {
        unifiedRenderer$noAmbientParticles = false;
        AmbientParticles.done();
    }

    /** How often the game looks: not at all when it is done here. Nothing else of the method changes, for mods that add to it. */
    @ModifyConstant(method = "animateTick(III)V", constant = @Constant(intValue = 667), require = 1)
    private int unifiedRenderer$look(int times, int x, int y, int z) {
        if (!unifiedRenderer$noAmbientParticles || getMarkerParticleTarget() != null) return times;
        AmbientParticles.look((ClientLevel) (Object) this, x, y, z);
        return 0;
    }

    @WrapOperation(method = "doAnimateTick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/attribute/EnvironmentAttributeSystem;getValue(Lnet/minecraft/world/attribute/EnvironmentAttribute;Lnet/minecraft/core/BlockPos;)Ljava/lang/Object;"), require = 1)
    private Object unifiedRenderer$known(EnvironmentAttributeSystem attributes, EnvironmentAttribute<?> attribute, BlockPos at, Operation<Object> original) {
        return unifiedRenderer$noAmbientParticles ? List.of() : original.call(attributes, attribute, at);
    }

    @Mixin(value = EnvironmentAttributeSystem.class, remap = false)
    abstract static class Attributes implements AmbientParticles.Layers {
        @Shadow @Final private Map<EnvironmentAttribute<?>, ?> attributeSamplers;

        @Override public List<? extends EnvironmentAttributeLayer<?>> unifiedRenderer$ambientParticleLayers() {
            return attributeSamplers.get(EnvironmentAttributes.AMBIENT_PARTICLES) instanceof AmbientParticles.Sampler access ? access.unifiedRenderer$layers() : null;
        }
    }

    @Mixin(targets = "net.minecraft.world.attribute.EnvironmentAttributeSystem$ValueSampler", remap = false)
    abstract static class Sampler implements AmbientParticles.Sampler {
        @Shadow @Final private List<? extends EnvironmentAttributeLayer<?>> layers;
        @Override public List<? extends EnvironmentAttributeLayer<?>> unifiedRenderer$layers() { return layers; }
    }
}
