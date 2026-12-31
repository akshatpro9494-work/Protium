package dev.unifiedrenderer.server.mixin.fluids;

import dev.unifiedrenderer.server.Downhill;
import org.spongepowered.asm.mixin.Mixin;

/** Has the methods already; only its class is hidden. */
@Mixin(targets = "net.minecraft.world.level.material.FlowingFluid$SpreadContext", remap = false)
abstract class SpreadContextMixin implements Downhill.Blocks {}
