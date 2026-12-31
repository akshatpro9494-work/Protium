package dev.unifiedrenderer.server.mixin.randomticks;

import dev.unifiedrenderer.server.TickingSections;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Collects the reports of the sections. */
@Mixin(value = LevelChunk.class, remap = false)
abstract class LevelChunkMixin implements TickingSections.Chunk {
    @Shadow @Final private Level level;
    @Unique private TickingSections unifiedRenderer$ticking;

    @Override public TickingSections unifiedRenderer$ticking() { return unifiedRenderer$ticking; }

    @Inject(method = "<init>(Lnet/minecraft/world/level/Level;Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/chunk/UpgradeData;Lnet/minecraft/world/ticks/LevelChunkTicks;Lnet/minecraft/world/ticks/LevelChunkTicks;J[Lnet/minecraft/world/level/chunk/LevelChunkSection;Lnet/minecraft/world/level/chunk/LevelChunk$PostLoadProcessor;Lnet/minecraft/world/level/levelgen/blending/BlendingData;)V", at = @At("RETURN"))
    private void unifiedRenderer$collect(CallbackInfo info) {
        var sections = ((LevelChunk) (Object) this).getSections();
        if (level.isClientSide() || sections.length > Long.SIZE) return;
        unifiedRenderer$ticking = new TickingSections(sections.length);
        for (int index = 0; index < sections.length; index++) ((TickingSections.Section) sections[index]).unifiedRenderer$report(unifiedRenderer$ticking, index);
    }
}
