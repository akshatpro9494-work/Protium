package dev.unifiedrenderer.server.mixin.chunks;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.TicketStorage;
import net.minecraft.world.level.saveddata.SavedData;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * What keeps the chunks loaded. Every tick the game goes through all of it to let the few entries that end after a time count down. Here only the
 * chunks with such entries are looked into.
 */
@Mixin(value = TicketStorage.class, remap = false)
abstract class TicketStorageMixin extends SavedData {
    @Shadow @Final private Long2ObjectOpenHashMap<List<Ticket>> tickets;
    /** The chunks with entries that end, and maybe some that had one. Null until the first tick. */
    @Unique private LongLinkedOpenHashSet unifiedRenderer$ending;

    @Shadow private TicketStorage.ChunkUpdated loadingChunkUpdatedListener;
    @Shadow private TicketStorage.ChunkUpdated simulationChunkUpdatedListener;

    @Shadow private boolean canTicketExpire(ChunkMap chunks, Ticket ticket, long chunk) { throw new AssertionError(); }
    @Shadow private static int getTicketLevelAt(List<Ticket> tickets, boolean simulation) { throw new AssertionError(); }
    @Shadow private void updateForcedChunks() { throw new AssertionError(); }

    @Inject(method = "addTicket(JLnet/minecraft/server/level/Ticket;)Z", at = @At("HEAD"))
    private void unifiedRenderer$add(long chunk, Ticket ticket, CallbackInfoReturnable<Boolean> info) {
        if (unifiedRenderer$ending != null && ticket.getType().hasTimeout()) unifiedRenderer$ending.add(chunk);
    }

    @Inject(method = "purgeStaleTickets", at = @At("HEAD"), cancellable = true)
    private void unifiedRenderer$countDown(ChunkMap chunks, CallbackInfo info) {
        info.cancel();
        if (unifiedRenderer$ending == null) unifiedRenderer$ending = new LongLinkedOpenHashSet(tickets.keySet());
        if (unifiedRenderer$quietly(chunks)) return;
        boolean forced = false;
        // In the order of the game, which is the order in which chunks are let go.
        for (var places = tickets.long2ObjectEntrySet().fastIterator(); places.hasNext(); ) {
            var place = places.next();
            long chunk = place.getLongKey();
            if (!unifiedRenderer$ending.contains(chunk)) continue;
            var here = place.getValue();
            boolean ending = false, loads = false, simulates = false;
            for (var entries = here.iterator(); entries.hasNext(); ) {
                var ticket = entries.next();
                var type = ticket.getType();
                if (!type.hasTimeout()) continue;
                if (canTicketExpire(chunks, ticket, chunk)) {
                    ticket.decreaseTicksLeft();
                    if (ticket.isTimedOut()) {
                        entries.remove();
                        loads |= type.doesLoad();
                        simulates |= type.doesSimulate();
                        forced |= type.equals(TicketType.FORCED);
                        continue;
                    }
                }
                ending = true;
            }
            if (!ending) unifiedRenderer$ending.remove(chunk);
            if (loads && loadingChunkUpdatedListener != null) loadingChunkUpdatedListener.update(chunk, getTicketLevelAt(here, false), false);
            if (simulates && simulationChunkUpdatedListener != null) simulationChunkUpdatedListener.update(chunk, getTicketLevelAt(here, true), false);
            if (here.isEmpty()) places.remove();
        }
        if (forced) updateForcedChunks();
        setDirty();
    }

    /**
     * Counts down where nothing comes of it: each entry that ends leaves another one that keeps its chunk just as much, as in almost every tick. Then the
     * order does not matter and only the few chunks are visited. False, and nothing done, if a chunk is let go.
     */
    @Unique private boolean unifiedRenderer$quietly(ChunkMap chunks) {
        for (var places = unifiedRenderer$ending.iterator(); places.hasNext(); ) {
            long chunk = places.nextLong();
            var here = tickets.get(chunk);
            if (here == null) places.remove();
            else for (var ticket : here) if (unifiedRenderer$ends(chunks, ticket, chunk) && !unifiedRenderer$replaced(chunks, ticket, here, chunk)) return false;
        }
        for (var places = unifiedRenderer$ending.iterator(); places.hasNext(); ) {
            long chunk = places.nextLong();
            boolean ending = false;
            for (var entries = tickets.get(chunk).iterator(); entries.hasNext(); ) {
                var ticket = entries.next();
                if (!ticket.getType().hasTimeout()) continue;
                if (canTicketExpire(chunks, ticket, chunk)) {
                    ticket.decreaseTicksLeft();
                    if (ticket.isTimedOut()) {
                        entries.remove();
                        continue;
                    }
                }
                ending = true;
            }
            if (!ending) places.remove();
        }
        setDirty();
        return true;
    }

    /** In this tick. */
    @Unique private boolean unifiedRenderer$ends(ChunkMap chunks, Ticket ticket, long chunk) {
        return ticket.getType().hasTimeout() && ((TicketAccess) ticket).unifiedRenderer$ticksLeft() <= 0 && canTicketExpire(chunks, ticket, chunk);
    }

    @Unique private boolean unifiedRenderer$replaced(ChunkMap chunks, Ticket ending, List<Ticket> all, long chunk) {
        var type = ending.getType();
        if (type.equals(TicketType.FORCED)) return false;
        for (var other : all) if (other != ending && other.getTicketLevel() <= ending.getTicketLevel() && (other.getType().doesLoad() || !type.doesLoad()) && (other.getType().doesSimulate() || !type.doesSimulate())
                && !unifiedRenderer$ends(chunks, other, chunk)) return true;
        return false;
    }
}
