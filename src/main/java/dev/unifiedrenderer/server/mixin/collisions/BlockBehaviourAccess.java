package dev.unifiedrenderer.server.mixin.collisions;

import net.minecraft.world.level.block.state.BlockBehaviour;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = BlockBehaviour.class, remap = false)
interface BlockBehaviourAccess {
    @Accessor boolean getHasCollision();
}
