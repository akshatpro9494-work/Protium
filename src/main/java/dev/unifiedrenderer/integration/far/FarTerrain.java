package dev.unifiedrenderer.integration.far;

import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.Zoom;
import dev.unifiedrenderer.integration.plain.PlainFar;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs.MeshBinding;
import dev.unifiedrenderer.integration.scene.TerrainMeshOwner;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import org.joml.FrustumIntersection;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Terrain beyond what Minecraft loads, from the save of a world on this computer. It is built once, area by area from near to
 * far, and stays until the player is elsewhere. Where the game's own sections arrive they take over, and where they go this
 * comes back. Fog keeps the edge of what is built out of sight.
 */
public final class FarTerrain {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    private static final boolean TELL = Boolean.getBoolean("unifiedrenderer.farLog");
    /** A zoomed view stays this long after it, since the player may look again. */
    private static final long KEEP_ZOOMED = 3_000_000_000L;
    /** Snow, water and plants change the world all the time: how often an area is built again for it, and any area. */
    private static final long REBUILD_AFTER = 20_000_000_000L, REBUILD_EVERY = 2_000_000_000L;
    /** The game's sections count as complete once none was missing for this long, which includes the time in which they fade in. */
    private static final long COMPLETE_AFTER = 800_000_000L;
    private static final int WAITING_TILES = 400, IN_WORK = 2 * FarBuilder.THREADS, GRID = 64;
    /** Terrain that went out of reach stays this much longer, in chunks. */
    private static final int KEPT = 4;

    /** What the terrain is made for. Anything else starts anew. */
    private record Look(ClientLevel level, ServerLevel server, boolean shaded, boolean occlusion, boolean cutoutLeaves, int blend, Object models) {}

    private static FarTerrain current;
    private static volatile ServerLevel watched;
    /** Whether meshes were closed that are still in the memory of the graphics card. */
    private static boolean closedSome;
    /** Chunks in which a block changed, added by the server. */
    private static final LongOpenHashSet changes = new LongOpenHashSet();

    private final Look look;
    private final FarBuilder builder;
    private final Long2ObjectOpenHashMap<FarArea> areas = new Long2ObjectOpenHashMap<>();
    private FarArea[] ordered = {};
    /** The groups that this draws near the game's sections. */
    private final FarArea.Group[] grid = new FarArea.Group[GRID * GRID];
    private boolean gridOld = true;
    private int centerX = Integer.MIN_VALUE, centerZ, cameraChunkX, cameraChunkZ;
    /** Up to where the game showed its sections in the last frame, in chunks. */
    private int gameReach;
    private double listedReach;
    private int inWork;
    private final List<FarArea> waiting = new ArrayList<>();
    private int waitingTiles;
    private final List<MeshBinding> visible = new ArrayList<>(), coming = new ArrayList<>();
    private final List<PlainFar.Tile> plain = new ArrayList<>();
    private final List<RenderSection> kept = new ArrayList<>(), hidden = new ArrayList<>();
    private boolean full;
    /** Up to where the player sees terrain, in chunks. */
    private double shown;
    private long frames, last = System.nanoTime(), started = last, complete, rebuilt;
    private int missing;

    private FarTerrain(Look look, SectionCompiler compiler) {
        this.look = look;
        builder = new FarBuilder(look.level, look.server, compiler, look.shaded, look.blend);
        shown = FarDistance.near();
    }

    /**
     * Once per frame, before the terrain is drawn.
     *
     * @param shaded whether a shader pack draws the frame
     * @return whether there is distant terrain
     */
    public static boolean frame(CameraRenderState camera, boolean shaded) {
        if (!Features.ACTIVE) return false;
        var server = FarDistance.reach() > FarDistance.near() ? server() : null;
        if (server == null) {
            end();
            return false;
        }
        var mc = Minecraft.getInstance();
        var models = mc.getModelManager().getBlockStateModelSet();
        var look = new Look(mc.level, server, shaded, mc.options.ambientOcclusion().get(), mc.options.cutoutLeaves().get(), mc.options.biomeBlendRadius().get(), models);
        if (current == null || !current.look.equals(look)) {
            end();
            current = new FarTerrain(look, new SectionCompiler(look.occlusion, look.cutoutLeaves, models, mc.getModelManager().getFluidStateModelSet(), mc.getBlockColors()));
            watched = server;
        }
        current.update(camera);
        return true;
    }

    private static ServerLevel server() {
        var mc = Minecraft.getInstance();
        if (!FarDistance.possible() || mc.getSingleplayerServer() == null || !mc.getSingleplayerServer().isRunning()) return null;
        return mc.getSingleplayerServer().getLevel(mc.level.dimension());
    }

    /** The memory it was in is gone, or nobody needs it. */
    public static void end() {
        if (current == null) return;
        watched = null;
        synchronized (changes) { changes.clear(); }
        current.close();
        current = null;
    }

    private void close() {
        builder.close();
        for (var area : areas.values()) area.close();
        closedSome = true;
        LOGGER.info("Distant terrain ends: {}", builder.statistics());
    }

    private void update(CameraRenderState camera) {
        long now = System.nanoTime();
        double seconds = Math.min(.1, (now - last) * 1e-9);
        last = now;
        frames++;
        double chunkX = camera.pos.x / 16, chunkZ = camera.pos.z / 16;
        move(chunkX, chunkZ);
        takeBuilt(now);
        store(now);
        if (frames % 16 == 0) takeChanges();
        look(camera, chunkX, chunkZ, now, seconds);
        if (gridOld) fillGrid();
    }

    /** Follows the player and the options. */
    private void move(double chunkX, double chunkZ) {
        int chunkAtX = (int) Math.floor(chunkX), chunkAtZ = (int) Math.floor(chunkZ), near = FarDistance.near();
        if (near != gameReach) {
            // The game begins again with all its sections. Until they are there, this shows everything.
            gameReach = near;
            gridOld = true;
            // What the game showed until now needs areas of its own.
            listedReach = 0;
            for (var area : ordered) for (var group : area.groups) group.unloaded();
        }
        if (chunkAtX != cameraChunkX || chunkAtZ != cameraChunkZ) {
            cameraChunkX = chunkAtX;
            cameraChunkZ = chunkAtZ;
            gridOld = true;
            // The game drops these sections before it hears of it from the server.
            for (var area : ordered) for (var group : area.groups) if (group.near && !inside(group)) group.unloaded();
        }
        int x = Math.floorDiv(chunkAtX, FarArea.CHUNKS), z = Math.floorDiv(chunkAtZ, FarArea.CHUNKS);
        double reach = Math.max(FarDistance.reach(), FarDistance.base());
        if (x == centerX && z == centerZ && reach == listedReach) return;
        centerX = x;
        centerZ = z;
        listedReach = reach;
        int side = (int) Math.ceil(reach / FarArea.CHUNKS) + 1;
        double inner = FarDistance.near() - 3 - 1.5 * FarArea.CHUNKS;
        for (int dz = -side; dz <= side; dz++) for (int dx = -side; dx <= side; dx++) {
            long key = ChunkPos.pack(x + dx, z + dz);
            if (areas.containsKey(key)) continue;
            var area = new FarArea(x + dx, z + dz);
            area.measure(chunkX, chunkZ);
            if (area.nearest <= reach + 2 && area.middle > inner) areas.put(key, area);
        }
        for (var all = areas.values().iterator(); all.hasNext(); ) {
            var area = all.next();
            area.measure(chunkX, chunkZ);
            boolean keep = area.zoomed != 0 || area.nearest <= reach + KEPT;
            if (keep && (area.middle > inner - KEPT || gameIsLate(area))) continue;
            drop(area);
            all.remove();
        }
        ordered = areas.values().toArray(FarArea[]::new);
        Arrays.sort(ordered, Comparator.comparingDouble(area -> area.middle));
        gridOld = true;
    }

    /** Whether the game still lacks land here that the player may see: it loads more slowly than one can fly. */
    private boolean gameIsLate(FarArea area) {
        if (area.scale == 0) return false;
        for (var group : area.groups) if (!group.near && (group.seen || group.missed != 0 || !loaded(group))) return true;
        return false;
    }

    private void drop(FarArea area) {
        if (area.next != null) waiting.remove(area);
        if (area.scale != 0) closedSome = true;
        area.close();
    }

    private void takeBuilt(long now) {
        for (FarArea.Built built; (built = builder.next()) != null; ) {
            inWork--;
            var area = built.area();
            area.building = false;
            if (area.closed) {
                built.close();
                continue;
            }
            if (area.next != null) {
                area.next.close();
                waiting.remove(area);
            }
            area.next = built;
            area.builtAt = now;
            waiting.add(area);
        }
    }

    /** Brings new terrain into video memory. An area changes only once all of it is there. */
    private void store(long now) {
        coming.clear();
        waitingTiles = 0;
        int budget = PlainFar.FRAME_BYTES;
        if (!look.shaded) full = false;
        for (var all = waiting.iterator(); all.hasNext(); ) {
            var area = all.next();
            boolean stored = true;
            for (var tiles : area.next.groups()) for (var tile : tiles) {
                if (tile.stored()) continue;
                waitingTiles++;
                if (tile.shaded() != null) coming.add(tile.shaded());
                else if (budget > 0) {
                    int bytes = tile.plain().store();
                    if (bytes < 0) full = true;
                    budget -= Math.abs(bytes);
                    if (tile.stored()) continue;
                }
                stored = false;
            }
            if (!stored) continue;
            all.remove();
            replace(area);
        }
    }

    private void replace(FarArea area) {
        boolean first = area.scale == 0;
        var built = area.next;
        area.next = null;
        for (int i = 0; i < 4; i++) {
            var group = area.groups[i];
            if (!group.tiles.isEmpty()) closedSome = true;
            group.tiles.forEach(FarArea.Tile::close);
            group.tiles = built.groups().get(i);
            // What the game shows already goes on showing.
            if (first && loaded(group)) {
                group.near = true;
                group.loaded = built.started();
            }
        }
        area.scale = built.scale();
        area.bottom = built.bottom();
        area.top = built.top();
        gridOld = true;
    }

    private void takeChanges() {
        long[] chunks;
        synchronized (changes) {
            if (changes.isEmpty()) return;
            chunks = changes.toLongArray();
            changes.clear();
        }
        for (long chunk : chunks) {
            builder.changed(chunk);
            int x = ChunkPos.getX(chunk), z = ChunkPos.getZ(chunk);
            for (int dz = -1; dz <= 1; dz += 2) for (int dx = -1; dx <= 1; dx += 2) {
                var area = areas.get(ChunkPos.pack(Math.floorDiv(x + dx, FarArea.CHUNKS), Math.floorDiv(z + dz, FarArea.CHUNKS)));
                if (area != null) area.changed = true;
            }
        }
    }

    /** What is in view, what is built next and how far one sees. */
    private void look(CameraRenderState camera, double chunkX, double chunkZ, long now, double seconds) {
        visible.clear();
        plain.clear();
        var frustum = new FrustumIntersection(new Matrix4f(camera.projectionMatrix).mul(camera.viewRotationMatrix), false);
        double base = FarDistance.base(), reach = FarDistance.reach(), zoom = Zoom.magnification();
        int near = FarDistance.near(), floor = look.level.getMinY(), ceiling = look.level.getMaxY() + 1;
        double end = reach;
        missing = 0;
        FarArea first = null, inView = null, better = null, changed = null;
        for (var area : ordered) {
            if (area.closed) continue;
            area.measure(chunkX, chunkZ);
            boolean built = area.scale != 0;
            int bottom = built ? area.bottom : floor, top = built ? area.top : ceiling;
            boolean seen = built && top <= bottom ? false : inView(frustum, camera, area, bottom, top);
            boolean zoomed = false;
            if (zoom > 1 && reach > near && seen) area.zoomed = now;
            if (area.zoomed != 0) {
                if (now - area.zoomed < KEEP_ZOOMED) zoomed = true;
                else {
                    area.zoomed = 0;
                    if (area.nearest > base + KEPT) {
                        drop(area);
                        areas.remove(ChunkPos.pack(area.x, area.z));
                        gridOld = true;
                        // The list is made again with the next step; until then the area is skipped.
                        listedReach = 0;
                        continue;
                    }
                }
            }
            boolean wanted = area.nearest <= base || zoomed && area.nearest <= reach;
            if (wanted && !built) {
                missing++;
                if (area.nearest < end && (area.nearest <= base || seen)) end = area.nearest;
            }
            if (wanted && !area.building && area.next == null) {
                int scale = FarDistance.scale(area.middle, zoomed ? Math.max(1, zoom) : 1, zoomed);
                if (!built) {
                    if (first == null) first = area;
                    if (inView == null && seen && area.middle < first.middle * 1.6 + 4) inView = area;
                } else if (scale != area.scale) {
                    // Not back and forth at the border between two kinds.
                    boolean clear = scale < area.scale || FarDistance.scale(area.middle - 3, zoomed ? Math.max(1, zoom) : 1, zoomed) == scale;
                    if (better == null && clear) better = area;
                } else if (area.changed && changed == null && seen && now - area.builtAt > REBUILD_AFTER && now - rebuilt > REBUILD_EVERY && !area.near()) changed = area;
            }
            if (area.nearest <= near + 3) for (var group : area.groups) follow(group, now);
            if (!built || !seen) continue;
            for (var group : area.groups) if (!group.near) for (var tile : group.tiles) {
                if (tile.shaded() != null) visible.add(tile.shaded());
                else plain.add(tile.plain());
            }
        }
        if (!full && waitingTiles < WAITING_TILES) {
            var next = inView != null ? inView : first != null ? first : better != null ? better : inWork == 0 ? changed : null;
            if (next != null && next == changed) rebuilt = now;
            else if (next != null) complete = 0;
            if (next != null && inWork < IN_WORK) start(next, zoom);
        }
        if (missing == 0 && waiting.isEmpty() && complete == 0) {
            complete = now;
            if (TELL) LOGGER.info("Distant terrain is complete up to {} chunks after {} s: {} areas, {}", (int) reach, (now - started) / 1_000_000_000, ordered.length, builder.statistics());
        }
        double target = Math.max(near, end);
        shown = Math.abs(target - shown) < .05 ? target : shown + (target - shown) * Math.min(1, seconds * 2);
    }

    private void start(FarArea area, double zoom) {
        boolean zoomed = area.zoomed != 0;
        area.building = true;
        area.changed = false;
        area.turn++;
        inWork++;
        builder.start(area, FarDistance.scale(area.middle, zoomed ? Math.max(1, zoom) : 1, zoomed));
    }

    private static boolean inView(FrustumIntersection frustum, CameraRenderState camera, FarArea area, int bottom, int top) {
        float x = (float) (area.x * 64 - camera.pos.x), z = (float) (area.z * 64 - camera.pos.z);
        return frustum.testAab(x, (float) (bottom - camera.pos.y), z, x + 64, (float) (top - camera.pos.y), z + 64);
    }

    /** Lets the game take over where its sections are complete. */
    private void follow(FarArea.Group group, long now) {
        if (group.near || group.tiles.isEmpty() || (group.x * 7 + group.z + frames & 7) != 0) return;
        if (!loaded(group)) {
            group.unloaded();
            return;
        }
        if (group.loaded == 0) group.loaded = now;
        if (!group.seen || now - Math.max(group.loaded, group.missed) < COMPLETE_AFTER) return;
        group.near = true;
        gridOld = true;
    }

    /** Whether the game shows all four chunks, wherever in its chunk the camera is. Its sections end in a circle. */
    private boolean inside(FarArea.Group group) {
        int near = FarDistance.near(), x = 2 * group.x - cameraChunkX, z = 2 * group.z - cameraChunkZ;
        int farX = Math.max(x + 2, 1 - x), farZ = Math.max(z + 2, 1 - z);
        return farX * farX + farZ * farZ <= near * near;
    }

    /** The game builds a section once the chunks around it are there. */
    private boolean loaded(FarArea.Group group) {
        if (!inside(group)) return false;
        var source = look.level.getChunkSource();
        for (int dz = -1; dz <= 2; dz++) for (int dx = -1; dx <= 2; dx++) if (!source.hasChunk(2 * group.x + dx, 2 * group.z + dz)) return false;
        return true;
    }

    private void fillGrid() {
        gridOld = false;
        Arrays.fill(grid, null);
        double around = FarDistance.near() * 1.5 + 6;
        for (var area : ordered) {
            if (area.nearest > around) break;
            for (var group : area.groups) if (!group.near && !group.tiles.isEmpty()) grid[(group.z & GRID - 1) * GRID + (group.x & GRID - 1)] = group;
        }
    }

    /** The game dropped a chunk. */
    public static void unloaded(int chunkX, int chunkZ) {
        if (current == null) return;
        var area = current.areas.get(ChunkPos.pack(chunkX >> 2, chunkZ >> 2));
        if (area == null) return;
        area.groups[(chunkX >> 1 & 1) + 2 * (chunkZ >> 1 & 1)].unloaded();
        current.gridOld = true;
    }

    /** A block of the running world changed. On the server's thread. */
    public static void changed(Level level, BlockPos at) {
        if (level != watched) return;
        synchronized (changes) { changes.add(ChunkPos.pack(at)); }
    }

    /** The game's sections without those that this draws instead. */
    public static List<RenderSection> near(List<RenderSection> seen) {
        if (current == null) return seen;
        return current.without(seen);
    }

    private List<RenderSection> without(List<RenderSection> seen) {
        kept.clear();
        hidden.clear();
        long now = last;
        for (int i = 0, count = seen.size(); i < count; i++) {
            var section = seen.get(i);
            long node = section.getSectionNode();
            int x = SectionPos.x(node) >> 1, z = SectionPos.z(node) >> 1;
            var group = grid[(z & GRID - 1) * GRID + (x & GRID - 1)];
            if (group == null || group.x != x || group.z != z) {
                kept.add(section);
                continue;
            }
            if (ready(section)) group.seen = true;
            else group.missed = now;
            hidden.add(section);
        }
        return kept;
    }

    private boolean ready(RenderSection section) {
        var mesh = section.getSectionMesh();
        if (mesh == CompiledSectionMesh.UNCOMPILED) return false;
        if (!(mesh instanceof CompiledSectionMesh compiled) || !compiled.hasRenderableLayers()) return true;
        if (!look.shaded) return ((PlainTerrain.Section) section).unifiedRenderer$place() >= 0;
        var binding = ((TerrainMeshOwner) (Object) compiled).unifiedRenderer$terrainInputs();
        return binding != null && binding.stored() != null;
    }

    /** Sections of the game that are kept out of the picture until all around them are there. */
    public static List<RenderSection> hidden() { return current == null ? List.of() : current.hidden; }

    public static List<MeshBinding> visible() { return current == null ? List.of() : current.visible; }
    public static List<MeshBinding> coming() { return current == null ? List.of() : current.coming; }
    public static List<PlainFar.Tile> plain() { return current == null ? List.of() : current.plain; }

    /** Whether some was closed since the last question. */
    public static boolean closedSome() {
        boolean some = closedSome;
        closedSome = false;
        return some;
    }

    /** What found no room stays away, and nothing more is built. */
    public static void full(boolean full) { if (current != null) current.full = full; }

    /** Up to where there is terrain, in chunks. */
    public static double shown() { return current == null ? Minecraft.getInstance().options.getEffectiveRenderDistance() : current.shown; }

    /** How far the projection has to reach, as the distance from which the game derives it. */
    public static int depth(int near) { return current == null ? near : Math.max(near, (int) Math.ceil(FarDistance.reach() / 3)); }

    /** Fog that belongs to the render distance moves out with the terrain, and haze that would hide all of it gets thinner. */
    public static void fog(FogData fog) {
        if (current == null) return;
        float blocks = (float) (current.shown * 16);
        fog.renderDistanceStart = blocks - Math.clamp(blocks / 10, 4, 64);
        fog.renderDistanceEnd = blocks;
        float thinner = Math.max(1, blocks / (FarDistance.GAME * 16));
        fog.environmentalEnd *= thinner;
    }

    /** Places of two by two chunks within the chosen distance that neither the game nor this draws. For the tests. */
    private int holes() {
        int holes = 0, side = (int) Math.ceil(FarDistance.base() / (double) FarArea.CHUNKS);
        for (int dz = -side; dz <= side; dz++) for (int dx = -side; dx <= side; dx++) {
            int x = Math.floorDiv(cameraChunkX, FarArea.CHUNKS) + dx, z = Math.floorDiv(cameraChunkZ, FarArea.CHUNKS) + dz;
            var area = areas.get(ChunkPos.pack(x, z));
            var asked = area != null ? area : new FarArea(x, z);
            asked.measure(cameraChunkX + .5, cameraChunkZ + .5);
            // The outermost row depends on where in its chunk the camera is. What is beyond the fog has not been made yet.
            if (asked.nearest > Math.min(shown, FarDistance.base()) - 1) continue;
            for (var group : asked.groups) if ((asked.scale == 0 || group.near) && !there(group)) holes++;
        }
        return holes;
    }

    /** Whether the game has all four chunks and shows them. */
    private boolean there(FarArea.Group group) {
        var source = look.level.getChunkSource();
        for (int i = 0; i < 4; i++) if (!source.hasChunk(2 * group.x + (i & 1), 2 * group.z + (i >> 1))) return false;
        return inside(group);
    }

    /** For the tests. */
    public static Map<String, Object> statistics() {
        if (current == null) return Map.of("active", false);
        int[] scales = new int[5];
        long tiles = 0;
        int near = 0;
        for (var area : current.ordered) {
            scales[area.scale]++;
            for (var group : area.groups) {
                tiles += group.tiles.size();
                if (group.near) near++;
            }
        }
        return Map.ofEntries(Map.entry("active", true), Map.entry("areas", current.ordered.length), Map.entry("missing", current.missing),
                Map.entry("waitingTiles", current.waitingTiles), Map.entry("inWork", current.inWork), Map.entry("full", current.full),
                Map.entry("tiles", tiles), Map.entry("full detail", scales[1]), Map.entry("two blocks", scales[2]), Map.entry("four blocks", scales[4]),
                Map.entry("groupsOfTheGame", near), Map.entry("holes", current.holes()), Map.entry("drawnTiles", current.visible.size() + current.plain.size()), Map.entry("shown", current.shown),
                Map.entry("complete", current.complete != 0), Map.entry("chunks", current.builder.statistics()));
    }
}
