package dev.unifiedrenderer.integration.far;

import dev.unifiedrenderer.integration.mixin.features.TicketsAccess;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.Ticket;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;

import java.util.HashMap;
import java.util.Map;

/**
 * Lets the world go on further away than the game can. The game marks the active chunks with one ticket at the player, and none
 * reaches further than 31 chunks; eight more around it reach the rest. They also load the chunks, which the game's own does not.
 */
public final class FarSimulation {
    /** Like the game's own tickets of a player, but none of its types loads and simulates without being saved. */
    private static final TicketType TYPE = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION | TicketType.FLAG_KEEP_DIMENSION_ACTIVE);
    /** Tickets move in steps of this many chunks, because moving one is work for thousands of chunks. */
    private static final int STEP = 4, REACH = 31, TICKS = 10;

    private final Map<ServerLevel, LongOpenHashSet> placed = new HashMap<>();

    /** Once per tick, on the server's thread. */
    public void tick(IntegratedServer now) {
        int distance = now.getPlayerList().getSimulationDistance();
        if (distance <= FarDistance.GAME && placed.isEmpty() || now.getTickCount() % TICKS != 0) return;
        for (var level : now.getAllLevels()) {
            var wanted = new LongArrayList();
            if (distance > FarDistance.GAME) for (var player : level.players()) {
                int x = Math.floorDiv(player.chunkPosition().x() + STEP / 2, STEP) * STEP, z = Math.floorDiv(player.chunkPosition().z() + STEP / 2, STEP) * STEP, aside = distance - REACH + STEP / 2;
                for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++) if (dx != 0 || dz != 0) wanted.add(ChunkPos.pack(x + dx * aside, z + dz * aside));
            }
            var there = placed.get(level);
            if (there == null) {
                if (wanted.isEmpty()) continue;
                placed.put(level, there = new LongOpenHashSet());
            }
            var ticket = new Ticket(TYPE, ChunkLevel.byStatus(FullChunkStatus.ENTITY_TICKING) - REACH);
            // One new one at a time: the server loads what is near the player first, and no tick has to do all of it.
            for (long chunk : wanted) if (there.add(chunk)) {
                add(level, chunk, ticket);
                break;
            }
            for (var all = there.iterator(); all.hasNext(); ) {
                long chunk = all.nextLong();
                // The old one stays until the new ones are there.
                if (wanted.contains(chunk) || !there.containsAll(wanted)) continue;
                all.remove();
                remove(level, chunk, ticket);
            }
            if (there.isEmpty()) placed.remove(level);
        }
    }

    private static void add(ServerLevel level, long chunk, Ticket ticket) { level.getChunkSource().addTicket(ticket, ChunkPos.unpack(chunk)); }
    private static void remove(ServerLevel level, long chunk, Ticket ticket) { ((TicketsAccess) level.getChunkSource()).unifiedRenderer$tickets().removeTicket(chunk, ticket); }
}
