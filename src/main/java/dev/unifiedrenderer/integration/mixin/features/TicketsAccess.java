package dev.unifiedrenderer.integration.mixin.features;

import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.world.level.TicketStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = ServerChunkCache.class, remap = false)
public interface TicketsAccess {
    @Accessor("ticketStorage") TicketStorage unifiedRenderer$tickets();
}
