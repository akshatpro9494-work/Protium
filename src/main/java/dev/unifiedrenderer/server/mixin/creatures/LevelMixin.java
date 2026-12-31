package dev.unifiedrenderer.server.mixin.creatures;

import dev.unifiedrenderer.server.Solid;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragonPart;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Collection;
import java.util.List;

/** A moving creature asks everybody near it whether they are in its way. Where no {@link Solid} creature is near, the answer is known. */
@Mixin(value = Level.class, remap = false)
abstract class LevelMixin implements LevelAccessor {
    @Shadow protected abstract LevelEntityGetter<Entity> getEntities();
    @Shadow public abstract Collection<EnderDragonPart> dragonParts();

    @Override public List<VoxelShape> getEntityCollisions(Entity mover, AABB box) {
        if (mover != null && !Solid.chooses(mover) && getEntities() instanceof Solid.Sections near && dragonParts().isEmpty()) {
            boolean[] found = {false};
            near.unifiedRenderer$sections().forEachAccessibleNonEmptySection(box.inflate(1e-7), section -> {
                if (!((Solid.Section) section).unifiedRenderer$hasSolid()) return Continuation.CONTINUE;
                found[0] = true;
                return Continuation.ABORT;
            });
            if (!found[0]) return List.of();
        }
        return LevelAccessor.super.getEntityCollisions(mover, box);
    }
}
