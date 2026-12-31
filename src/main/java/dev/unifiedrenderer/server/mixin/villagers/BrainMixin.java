package dev.unifiedrenderer.server.mixin.villagers;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.Behavior;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.GateBehavior;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.schedule.Activity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** What a creature may do lies in sets in maps in a map, and it goes through all of it twice a tick. Here it is one list, in the same order,
 * with a bit for each that may be running. */
@Mixin(value = Brain.class, remap = false)
abstract class BrainMixin<E extends LivingEntity> {
    @Shadow @Final private Map<Integer, Map<Activity, Set<BehaviorControl<? super E>>>> availableBehaviorsByPriority;
    @Shadow @Final private Set<Activity> activeActivities;

    /** All of them. Those of one set lie side by side; the set ends before unifiedRenderer$ends and belongs to the activity at the same place. */
    @Unique private BehaviorControl<? super E>[] unifiedRenderer$behaviors;
    @Unique private int[] unifiedRenderer$ends;
    @Unique private Activity[] unifiedRenderer$activities;
    /** Which may be running, 64 in each number. Those of a kind the game does not have always may, because who knows how they start. */
    @Unique private long[] unifiedRenderer$running, unifiedRenderer$strange;

    @Inject(method = {"addActivity", "removeAllBehaviors"}, at = @At("RETURN"))
    private void unifiedRenderer$changed(CallbackInfo info) { unifiedRenderer$behaviors = null; }

    @SuppressWarnings("unchecked")
    @Unique private void unifiedRenderer$collect() {
        var activities = new ArrayList<Activity>();
        var behaviors = new ArrayList<BehaviorControl<? super E>>();
        var ends = new IntArrayList();
        for (var byActivity : availableBehaviorsByPriority.values()) byActivity.forEach((activity, set) -> {
            activities.add(activity);
            behaviors.addAll(set);
            ends.add(behaviors.size());
        });
        unifiedRenderer$activities = activities.toArray(Activity[]::new);
        unifiedRenderer$ends = ends.toIntArray();
        unifiedRenderer$behaviors = behaviors.toArray(BehaviorControl[]::new);
        unifiedRenderer$running = new long[(behaviors.size() + 63) / 64];
        unifiedRenderer$strange = new long[unifiedRenderer$running.length];
        for (int index = 0; index < behaviors.size(); index++) {
            var behavior = behaviors.get(index);
            if (behavior.getStatus() == Behavior.Status.RUNNING) unifiedRenderer$running[index >> 6] |= 1L << index;
            if (!(behavior instanceof Behavior || behavior instanceof GateBehavior || behavior instanceof OneShot)) unifiedRenderer$strange[index >> 6] |= 1L << index;
        }
    }

    @Inject(method = "getRunningBehaviors", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$running(CallbackInfoReturnable<List<BehaviorControl<? super E>>> info) {
        if (unifiedRenderer$behaviors == null) unifiedRenderer$collect();
        var found = new ObjectArrayList<BehaviorControl<? super E>>();
        for (int word = 0; word < unifiedRenderer$running.length; word++) for (long rest = unifiedRenderer$running[word] | unifiedRenderer$strange[word]; rest != 0; rest &= rest - 1) {
            var behavior = unifiedRenderer$behaviors[(word << 6) + Long.numberOfTrailingZeros(rest)];
            if (behavior.getStatus() == Behavior.Status.RUNNING) found.add(behavior);
            else unifiedRenderer$running[word] &= ~Long.lowestOneBit(rest);
        }
        info.setReturnValue(found);
    }

    @Inject(method = "startEachNonRunningBehavior", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$start(ServerLevel level, E body, CallbackInfo info) {
        info.cancel();
        if (unifiedRenderer$behaviors == null) unifiedRenderer$collect();
        long time = level.getGameTime();
        var behaviors = unifiedRenderer$behaviors;
        var ends = unifiedRenderer$ends;
        var activities = unifiedRenderer$activities;
        long[] running = unifiedRenderer$running, strange = unifiedRenderer$strange;
        for (int set = 0, index = 0; set < ends.length; index = ends[set++]) {
            if (!activeActivities.contains(activities[set])) continue;
            for (; index < ends[set]; index++) {
                var behavior = behaviors[index];
                if (((running[index >> 6] | strange[index >> 6]) & 1L << index) != 0 && behavior.getStatus() != Behavior.Status.STOPPED) continue;
                if (behavior.tryStart(level, body, time)) running[index >> 6] |= 1L << index;
            }
        }
    }
}
