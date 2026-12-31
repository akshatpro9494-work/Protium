package dev.unifiedrenderer.server.mixin.villagers;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.ShufflingList;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/** Goes through its few behaviors directly instead of through two streams a tick. */
@Mixin(value = GateBehavior.class, remap = false)
abstract class GateBehaviorMixin<E extends LivingEntity> {
    @Shadow @Final private ShufflingList<BehaviorControl<? super E>> behaviors;
    @Shadow @Final private Set<MemoryModuleType<?>> exitErasedMemories;
    @Shadow private Behavior.Status status;

    @Shadow public abstract void doStop(ServerLevel level, E body, long time);

    @Inject(method = "tickOrStop", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$tick(ServerLevel level, E body, long time, CallbackInfo info) {
        info.cancel();
        var entries = unifiedRenderer$entries();
        for (int index = 0; index < entries.size(); index++) {
            var behavior = entries.get(index).getData();
            if (behavior.getStatus() == Behavior.Status.RUNNING) behavior.tickOrStop(level, body, time);
        }
        for (int index = 0; index < entries.size(); index++) if (entries.get(index).getData().getStatus() == Behavior.Status.RUNNING) return;
        doStop(level, body, time);
    }

    /** Starts the first that can start, or all, by the rule of the behavior. */
    @WrapOperation(method = "tryStart", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/ai/behavior/GateBehavior$RunningPolicy;apply(Ljava/util/stream/Stream;Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/entity/LivingEntity;J)V"))
    private void unifiedRenderer$start(GateBehavior.RunningPolicy rule, Stream<BehaviorControl<? super E>> unused, ServerLevel level, LivingEntity same, long time, Operation<Void> ask, ServerLevel in, E body, long now) {
        var entries = unifiedRenderer$entries();
        for (int index = 0; index < entries.size(); index++) {
            var behavior = entries.get(index).getData();
            if (behavior.getStatus() == Behavior.Status.STOPPED && behavior.tryStart(level, body, time) && rule == GateBehavior.RunningPolicy.RUN_ONE) return;
        }
    }

    @Inject(method = "doStop", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$stop(ServerLevel level, E body, long time, CallbackInfo info) {
        info.cancel();
        status = Behavior.Status.STOPPED;
        var entries = unifiedRenderer$entries();
        for (int index = 0; index < entries.size(); index++) {
            var behavior = entries.get(index).getData();
            if (behavior.getStatus() == Behavior.Status.RUNNING) behavior.doStop(level, body, time);
        }
        if (!exitErasedMemories.isEmpty()) exitErasedMemories.forEach(body.getBrain()::eraseMemory);
    }

    @SuppressWarnings("unchecked")
    @Unique private List<ShufflingList.WeightedEntry<BehaviorControl<? super E>>> unifiedRenderer$entries() { return ((ShufflingListAccess<BehaviorControl<? super E>>) (Object) behaviors).unifiedRenderer$entries(); }
}
