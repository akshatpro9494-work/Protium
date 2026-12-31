package dev.unifiedrenderer.integration.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.unifiedrenderer.integration.entities.HiddenEntities;
import net.minecraft.client.Camera;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.client.renderer.feature.ModelFeatureRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.BitSet;

/** See {@link HiddenEntities}. */
@Mixin(value = LevelExtractor.class, remap = false)
abstract class HiddenEntitiesMixin {
    @Shadow @Final private LevelRenderer levelRenderer;
    @Shadow @Final private LevelRenderState levelRenderState;

    @Inject(method = "extractVisibleEntities", at = @At("HEAD"), require = 1)
    private void unifiedRenderer$lookForEntities(Camera camera, Frustum frustum, DeltaTracker time, LevelRenderState state, CallbackInfo callback) {
        var eye = camera.position();
        HiddenEntities.look(levelRenderer.viewArea(), levelRenderState, eye.x, eye.y, eye.z);
    }

    @WrapOperation(method = "extractVisibleEntities", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/extract/LevelExtractor;isEntityVisible(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDFJ)Z"), require = 1)
    private boolean unifiedRenderer$seen(LevelExtractor extractor, Entity entity, Frustum frustum, double x, double y, double z, float partial, long fade, Operation<Boolean> original) {
        return original.call(extractor, entity, frustum, x, y, z, partial, fade) && !HiddenEntities.hidden(entity, partial);
    }

    // The first of two calls: block entities of sections. The others, such as beacons, can be seen from afar.
    @WrapOperation(method = "extractVisibleBlockEntities", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/client/renderer/blockentity/BlockEntityRenderDispatcher;tryExtractRenderState(Lnet/minecraft/world/level/block/entity/BlockEntity;FLnet/minecraft/client/renderer/feature/ModelFeatureRenderer$CrumblingOverlay;Z)Lnet/minecraft/client/renderer/blockentity/state/BlockEntityRenderState;"), require = 1)
    private BlockEntityRenderState unifiedRenderer$seenBlock(BlockEntityRenderDispatcher dispatcher, BlockEntity block, float partial,
            ModelFeatureRenderer.CrumblingOverlay cracks, boolean global, Operation<BlockEntityRenderState> original) {
        return HiddenEntities.hidden(block, dispatcher) ? null : original.call(dispatcher, block, partial, cracks, global);
    }

    @Mixin(value = EntityRenderer.class, remap = false)
    abstract static class Renderer<T extends Entity> implements HiddenEntities.Renderer {
        @Shadow protected abstract AABB getBoundingBoxForCulling(T entity, float partial);
        @Shadow protected abstract boolean shouldShowName(T entity, double distance);
        @SuppressWarnings("unchecked") @Override public AABB unifiedRenderer$box(Entity entity, float partial) { return getBoundingBoxForCulling((T) entity, partial); }
        @SuppressWarnings("unchecked") @Override public boolean unifiedRenderer$showsName(Entity entity, double distance) { return shouldShowName((T) entity, distance); }
    }

    /** The game marks the solid blocks of a section while it builds the mesh. They stay with what it makes of them. */
    @Mixin(value = VisGraph.class, remap = false)
    abstract static class Marked {
        @Shadow @Final private BitSet bitSet;
        /** Taken before: the game's search marks the air it reaches in the same set. */
        @WrapMethod(method = "resolve")
        private VisibilitySet unifiedRenderer$keep(Operation<VisibilitySet> original) {
            long[] solid = HiddenEntities.solid(bitSet);
            var set = original.call();
            ((HiddenEntities.Solid) set).unifiedRenderer$solid(solid);
            return set;
        }
    }

    @Mixin(value = VisibilitySet.class, remap = false)
    abstract static class Kept implements HiddenEntities.Solid {
        @Unique private long[] unifiedRenderer$solid;
        @Override public long[] unifiedRenderer$solid() { return unifiedRenderer$solid; }
        @Override public void unifiedRenderer$solid(long[] blocks) { unifiedRenderer$solid = blocks; }
    }

    @Mixin(value = CompiledSectionMesh.class, remap = false)
    abstract static class Mesh implements HiddenEntities.Solid {
        @Shadow @Final private VisibilitySet visibilitySet;
        @Override public long[] unifiedRenderer$solid() { return ((HiddenEntities.Solid) visibilitySet).unifiedRenderer$solid(); }
    }

    @Mixin(value = SectionRenderDispatcher.RenderSection.class, remap = false)
    abstract static class Section implements HiddenEntities.Solid {
        @Unique private volatile long[] unifiedRenderer$solid;
        @Override public long[] unifiedRenderer$solid() { return unifiedRenderer$solid; }

        @Inject(method = "setSectionMesh", at = @At("HEAD"), require = 1)
        private void unifiedRenderer$drawn(SectionMesh mesh, CallbackInfoReturnable<SectionMesh> callback) {
            unifiedRenderer$solid = mesh instanceof HiddenEntities.Solid solid ? solid.unifiedRenderer$solid() : null;
        }

        @Inject(method = "reset", at = @At("HEAD"), require = 1)
        private void unifiedRenderer$undrawn(CallbackInfo callback) { unifiedRenderer$solid = null; }
    }
}
