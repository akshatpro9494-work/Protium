package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.integration.scene.TerrainBlockColorPolicy;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.color.block.BlockTintSource;
import net.minecraft.world.level.block.Block;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.*;

/** Observes duplicate native registrations, including duplicates during initial registration. */
@Mixin(value=BlockColors.class,remap=false)
abstract class BlockColorsTerrainMixin implements TerrainBlockColorPolicy {
    @Shadow @Final private Map<Block,List<BlockTintSource>> sources;
    @Unique private final Set<Block> unifiedRenderer$overridden=Collections.newSetFromMap(new IdentityHashMap<>());
    @Inject(method="register",at=@At("HEAD"),require=1)
    private void unifiedRenderer$registration(List<BlockTintSource> tints,Block[] blocks,CallbackInfo callback){
        Set<Block> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        for(Block block:blocks)if(sources.get(block)!=null||!seen.add(block))unifiedRenderer$overridden.add(block);
    }
    @Override public boolean unifiedRenderer$tintProviderOverridden(Block block){return unifiedRenderer$overridden.contains(Objects.requireNonNull(block));}
}
