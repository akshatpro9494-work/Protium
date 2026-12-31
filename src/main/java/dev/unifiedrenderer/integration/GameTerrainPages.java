package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Terrain;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The game's own vertices of the world, in pages of 128 MB. With a shader pack nobody draws them, but the game has to have
 * them when it takes over. So they are the first to leave a full card, which costs no frame anything, and they come back when
 * the game draws for good.
 */
public final class GameTerrainPages {
    /** One page of the game. */
    public interface Page {
        GpuBuffer unifiedRenderer$buffer();
        void unifiedRenderer$buffer(GpuBuffer buffer);
    }

    /** A page that is copied piece by piece. Meanwhile the game uses the old one and writes to both. */
    private static final class Move {
        final Page page;
        final GpuBuffer from, to;
        long done;

        Move(Page page, GpuBuffer to) {
            this.page = page;
            this.from = page.unifiedRenderer$buffer();
            this.to = to;
        }
    }

    /** Copied in one tick; over PCIe this takes the GPU about a millisecond. */
    private static final long PIECE_BYTES = 16L << 20;

    private static final List<Page> pages = new ArrayList<>();
    private static boolean unused;
    /** What the renderer of the shader pack will still take on the card. */
    private static long reserve;
    private static long moves;
    private static SparePage spare;
    private static Move move;

    private GameTerrainPages() {}

    /** @return a new page for the game outside the card, or null when it should make one itself */
    public static GpuBuffer create(int usage, long bytes) {
        if (!Offload.ENABLED || !unused || (usage & Terrain.VERTICES) == 0 || VideoMemory.fits(bytes + reserve)) return null;
        return spare(usage, bytes).take();
    }

    public static void created(Page page) { if (Offload.ENABLED && (page.unifiedRenderer$buffer().usage() & Terrain.VERTICES) != 0) pages.add(page); }

    /** What they take on the card. */
    static long cardBytes() {
        long bytes = 0;
        for (var page : pages) {
            var buffer = page.unifiedRenderer$buffer();
            if (!buffer.isClosed() && !Offload.holds(buffer)) bytes += buffer.size();
        }
        return bytes;
    }

    /** Where the game has to write the same bytes as to {@code written}, or null. */
    public static GpuBuffer copyOf(GpuBuffer written) { return move != null && move.from == written ? move.to : null; }

    /**
     * Between two frames, so that nothing that is being recorded reads a page that goes.
     *
     * @param unused  whether the renderer of a shader pack draws the world, or is about to
     * @param reserve what that renderer will still take
     */
    static void tick(boolean unused, long reserve) {
        GameTerrainPages.reserve = reserve;
        if (GameTerrainPages.unused != unused) {
            GameTerrainPages.unused = unused;
            cancel();
        }
        pages.removeIf(page -> page.unifiedRenderer$buffer().isClosed());
        if (move != null && move.from.isClosed()) cancel();
        if (move != null) {
            step();
            return;
        }
        // The game will want one more page some day, and then at once.
        if (unused && !pages.isEmpty()) {
            var last = pages.getLast().unifiedRenderer$buffer();
            if (!VideoMemory.fits(last.size() + Math.max(reserve, 2 * VideoMemory.PAGE_BYTES))) spare(last.usage(), last.size()).prepare();
        }
        // The last page made is the one that the game fills, and it has most room for the card.
        for (int i = pages.size() - 1; i >= 0; i--) {
            var from = pages.get(i).unifiedRenderer$buffer();
            if (Offload.holds(from) == unused) continue;
            if (unused) leave(pages.get(i), from);
            else if (VideoMemory.fits(from.size())) move = new Move(pages.get(i),
                    RenderSystem.getDevice().createBuffer(() -> "Terrain page of the game", from.usage() & ~Offload.USAGE, from.size()));
            return;
        }
        if (!unused) release();
    }

    private static void leave(Page page, GpuBuffer from) {
        if (!VideoMemory.crowded()) return;
        var next = spare(from.usage(), from.size());
        if (next.ready()) {
            var to = next.take();
            if (to == null) return;
            if (moves == 0) LoggerFactory.getLogger("protium").info("The video memory is full ({}): the game's own terrain goes to the computer's memory", VideoMemory.describe());
            move = new Move(page, to);
        } else next.prepare();
    }

    private static void step() {
        long bytes = Math.min(PIECE_BYTES, move.from.size() - move.done);
        RenderSystem.getDevice().createCommandEncoder().copyToBuffer(move.from.slice(move.done, bytes), move.to.slice(move.done, bytes));
        move.done += bytes;
        if (move.done < move.from.size()) return;
        move.page.unifiedRenderer$buffer(move.to);
        move.from.close();
        move = null;
        moves++;
    }

    private static void cancel() {
        if (move != null) move.to.close();
        move = null;
    }

    private static SparePage spare(int usage, long bytes) {
        if (spare == null || !spare.is(usage, bytes)) {
            release();
            spare = new SparePage("Terrain page of the game", usage, bytes, false);
        }
        return spare;
    }

    private static void release() {
        if (spare != null) spare.close();
        spare = null;
    }

    /** Before the device goes. */
    static void close() {
        cancel();
        release();
    }

    /** Pages and those of them in the computer's memory, and how many were moved. */
    static Map<String, Object> statistics() {
        return Map.of("pages", pages.size(), "offloaded", pages.stream().filter(page -> Offload.holds(page.unifiedRenderer$buffer())).count(), "moves", moves);
    }
}
