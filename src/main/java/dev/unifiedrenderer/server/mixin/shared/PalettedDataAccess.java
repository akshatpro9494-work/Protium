package dev.unifiedrenderer.server.mixin.shared;

import dev.unifiedrenderer.server.SectionReader;
import net.minecraft.util.BitStorage;
import net.minecraft.world.level.chunk.Palette;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.world.level.chunk.PalettedContainer$Data", remap = false)
interface PalettedDataAccess extends SectionReader.Data {
    @Override @Accessor("storage") BitStorage unifiedRenderer$storage();
    @Override @Accessor("palette") Palette<?> unifiedRenderer$palette();
}
