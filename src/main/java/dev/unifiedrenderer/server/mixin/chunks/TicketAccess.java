package dev.unifiedrenderer.server.mixin.chunks;

import net.minecraft.server.level.Ticket;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = Ticket.class, remap = false)
interface TicketAccess {
    @Accessor("ticksLeft") long unifiedRenderer$ticksLeft();
}
