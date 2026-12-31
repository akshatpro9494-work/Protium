package dev.unifiedrenderer.server.mixin.redstone;

import net.minecraft.world.level.block.state.BlockBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = BlockBehaviour.Properties.class, remap = false)
interface PropertiesAccess {
    @Accessor("isRedstoneConductor") BlockBehaviour.StatePredicate unifiedRenderer$conducts();
}
