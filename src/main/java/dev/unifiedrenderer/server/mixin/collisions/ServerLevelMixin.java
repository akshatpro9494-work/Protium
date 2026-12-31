package dev.unifiedrenderer.server.mixin.collisions;

import dev.unifiedrenderer.server.Footing;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.minecart.AbstractMinecart;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.WritableLevelData;
import net.minecraft.world.phys.AABB;
import org.spongepowered.asm.mixin.Mixin;

import java.util.Optional;

/** Looks right below a creature first. A minecart leaves out some blocks and is left to the game. */
@Mixin(value = ServerLevel.class, remap = false)
abstract class ServerLevelMixin extends Level {
    private ServerLevelMixin(WritableLevelData data, ResourceKey<Level> key, RegistryAccess access, Holder<DimensionType> type, boolean client, boolean debug, long seed, int updates) {
        super(data, key, access, type, client, updates);
    }

    @Override public Optional<BlockPos> findSupportingBlock(Entity creature, AABB feet) {
        var below = creature instanceof AbstractMinecart ? null : Footing.below(this, creature.position(), feet);
        return below != null ? Optional.of(below) : super.findSupportingBlock(creature, feet);
    }
}
