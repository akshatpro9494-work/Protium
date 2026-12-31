package dev.unifiedrenderer.integration.mixin.features;

import com.mojang.serialization.Codec;
import net.minecraft.client.OptionInstance;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = OptionInstance.class, remap = false)
public interface OptionAccess<T> {
    @Accessor("codec") @Mutable void unifiedRenderer$codec(Codec<T> codec);
    @Accessor("tooltip") @Mutable void unifiedRenderer$tooltip(OptionInstance.TooltipSupplier<T> tooltip);
}
