package dev.unifiedrenderer.server.mixin.villagers;

import net.minecraft.world.entity.ai.behavior.ShufflingList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

@Mixin(value = ShufflingList.class, remap = false)
interface ShufflingListAccess<U> {
    @Accessor("entries") List<ShufflingList.WeightedEntry<U>> unifiedRenderer$entries();
}
