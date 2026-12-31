package dev.unifiedrenderer.server.mixin.chunks;

import net.minecraft.world.level.chunk.HashMapPalette;
import net.minecraft.world.level.chunk.LinearPalette;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Every look at a block ends in one of four kinds of palette. Java can follow a call only up to two kinds, so the two of ordinary terrain are named here. */
@Mixin(value = PalettedContainer.class, remap = false)
abstract class PalettedContainerMixin {
    @Redirect(method = "get(I)Ljava/lang/Object;", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/Palette;valueFor(I)Ljava/lang/Object;"))
    private Object unifiedRenderer$value(Palette<?> palette, int id) {
        if (palette instanceof HashMapPalette<?> many) return many.valueFor(id);
        return palette instanceof LinearPalette<?> few ? few.valueFor(id) : palette.valueFor(id);
    }
}
