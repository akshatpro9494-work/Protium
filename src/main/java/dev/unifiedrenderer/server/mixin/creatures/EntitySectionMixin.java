package dev.unifiedrenderer.server.mixin.creatures;

import dev.unifiedrenderer.server.BoxedSection;
import dev.unifiedrenderer.server.Solid;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;

/** Holds the boxes of its creatures, in the order in which the game has them, and counts the {@link Solid} ones. */
@Mixin(value = EntitySection.class, remap = false)
abstract class EntitySectionMixin<T extends EntityAccess> implements Solid.Section, BoxedSection {
    @Unique private static final int unifiedRenderer$EDGES = 6;

    @Unique private EntityAccess[] unifiedRenderer$creatures = new EntityAccess[4];
    @Unique private double[] unifiedRenderer$boxes = new double[4 * unifiedRenderer$EDGES];
    @Unique private int unifiedRenderer$count, unifiedRenderer$solid;
    /** Something in here cannot tell when it moves. */
    @Unique private boolean unifiedRenderer$strange;

    @Override public boolean unifiedRenderer$hasSolid() { return unifiedRenderer$solid > 0; }

    @Override public void unifiedRenderer$moved(int place, AABB box) {
        var boxes = unifiedRenderer$boxes;
        int at = place * unifiedRenderer$EDGES;
        boxes[at] = box.minX;
        boxes[at + 1] = box.minY;
        boxes[at + 2] = box.minZ;
        boxes[at + 3] = box.maxX;
        boxes[at + 4] = box.maxY;
        boxes[at + 5] = box.maxZ;
    }

    @Override public boolean unifiedRenderer$any(AABB box) {
        if (unifiedRenderer$strange) return true;
        for (int place = 0, at = 0; place < unifiedRenderer$count; place++, at += unifiedRenderer$EDGES) if (unifiedRenderer$touches(at, box)) return true;
        return false;
    }

    @Unique private boolean unifiedRenderer$touches(int at, AABB box) {
        var boxes = unifiedRenderer$boxes;
        return boxes[at] < box.maxX && boxes[at + 3] > box.minX && boxes[at + 1] < box.maxY && boxes[at + 4] > box.minY && boxes[at + 2] < box.maxZ && boxes[at + 5] > box.minZ;
    }

    @Inject(method = "add", at = @At("RETURN"))
    private void unifiedRenderer$added(T creature, CallbackInfo info) {
        if (Solid.canBlock(creature)) unifiedRenderer$solid++;
        int place = unifiedRenderer$count++;
        if (place == unifiedRenderer$creatures.length) {
            unifiedRenderer$creatures = Arrays.copyOf(unifiedRenderer$creatures, place * 2);
            unifiedRenderer$boxes = Arrays.copyOf(unifiedRenderer$boxes, place * 2 * unifiedRenderer$EDGES);
        }
        unifiedRenderer$creatures[place] = creature;
        unifiedRenderer$moved(place, creature.getBoundingBox());
        if (creature instanceof Member member) member.unifiedRenderer$join(this, place);
        else unifiedRenderer$strange = true;
    }

    @Inject(method = "remove", at = @At("RETURN"))
    private void unifiedRenderer$removed(T creature, CallbackInfoReturnable<Boolean> info) {
        if (!info.getReturnValueZ()) return;
        if (Solid.canBlock(creature)) unifiedRenderer$solid--;
        var creatures = unifiedRenderer$creatures;
        int place = creature instanceof Member member ? member.unifiedRenderer$place(this) : -1;
        if (place < 0 || creatures[place] != creature) for (place = 0; creatures[place] != creature; ) place++;
        int last = --unifiedRenderer$count;
        System.arraycopy(creatures, place + 1, creatures, place, last - place);
        System.arraycopy(unifiedRenderer$boxes, (place + 1) * unifiedRenderer$EDGES, unifiedRenderer$boxes, place * unifiedRenderer$EDGES, (last - place) * unifiedRenderer$EDGES);
        creatures[last] = null;
        if (creature instanceof Member member && member.unifiedRenderer$place(this) >= 0) member.unifiedRenderer$join(null, 0);
        for (; place < last; place++) if (creatures[place] instanceof Member member) member.unifiedRenderer$join(this, place);
    }

    @SuppressWarnings("unchecked")
    @Inject(method = "getEntities(Lnet/minecraft/world/phys/AABB;Lnet/minecraft/util/AbortableIterationConsumer;)Lnet/minecraft/util/Continuation;", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$search(AABB box, AbortableIterationConsumer<T> consumer, CallbackInfoReturnable<Continuation> info) {
        if (unifiedRenderer$strange) return;
        for (int place = 0, at = 0; place < unifiedRenderer$count; place++, at += unifiedRenderer$EDGES) {
            if (unifiedRenderer$touches(at, box) && consumer.accept((T) unifiedRenderer$creatures[place]).shouldAbort()) {
                info.setReturnValue(Continuation.ABORT);
                return;
            }
        }
        info.setReturnValue(Continuation.CONTINUE);
    }
}
