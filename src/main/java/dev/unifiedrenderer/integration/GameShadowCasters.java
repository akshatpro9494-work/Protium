package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.integration.inputs.LegacyShadowCulling;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.client.RotatingSectionStorage;
import net.minecraft.client.SectionUpdateTracker;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Selects shadow terrain from the loaded view area and admits it to the game's existing section queue. */
public final class GameShadowCasters {
    public interface SectionAccess {
        RotatingSectionStorage<RenderSection> unifiedRenderer$shadowSections();
    }

    public interface UpdateAccess {
        SectionUpdateTracker unifiedRenderer$shadowSectionUpdates();
    }

    private ClientLevel world;
    private ViewArea view;
    /** The selected sections and the place each had then; the game moves sections as the player moves. Reused each frame. */
    private final ObjectArrayList<RenderSection> selected = new ObjectArrayList<>(), current = new ObjectArrayList<>(), union = new ObjectArrayList<>();
    private final LongArrayList nodes = new LongArrayList();
    private final ObjectArrayList<CompiledSectionMesh> blockEntities = new ObjectArrayList<>();
    /** All sections of the view area in its order: rows of x, then y, then z. */
    private RenderSection[] grid = {};
    private int width, height;
    /** The columns of one z that may cast, and where they are. */
    private int[] columns = {}, columnX = {}, columnZ = {};
    /** By section index: the last union that has the section. */
    private int[] unions = {};
    private int unionId, loaded, queued, lastAdded;

    void select(LevelRenderer renderer, MinecraftFrameInputs.Snapshot frame) {
        select(renderer, frame, Set.of());
    }

    void select(LevelRenderer renderer, MinecraftFrameInputs.Snapshot frame, Set<Long> comparisonNodes) {
        GameInputDispatch.requireActive(frame, GameInputDispatch.Boundary.BEFORE_SCENE);
        var client = Minecraft.getInstance();
        var area = renderer.viewArea();
        if (client.level == null || area == null) {
            clear();
            return;
        }
        var culling = comparisonNodes.isEmpty() ? GameShadowInputs.cullingFor(frame) : null;
        TerrainReach.casting(culling);
        if (world != client.level || view != area) {
            clear();
            arrange(((SectionAccess) (Object) area).unifiedRenderer$shadowSections());
        }
        world = client.level;
        view = area;
        selected.clear();
        nodes.clear();
        var chunks = world.getChunkSource();
        int lowest = SectionPos.sectionToBlockCoord(area.minSectionY()) + 8, highest = lowest + 16 * (height - 1);
        loaded = 0;
        // At 32 chunks there are 100,000 sections. Only those of columns that may cast are looked at one by one.
        for (int z = 0; z < width; z++) {
            int slab = z * height * width, found = 0;
            for (int x = 0; x < width; x++) {
                var origin = grid[slab + x].getRenderOrigin();
                int blockX = origin.getX(), blockZ = origin.getZ();
                if (chunks.getChunk(SectionPos.blockToSectionCoord(blockX), SectionPos.blockToSectionCoord(blockZ), ChunkStatus.FULL, false) == null) continue;
                loaded += height;
                if (culling != null && !culling.terrainColumnVisible(blockX + 8, blockZ + 8, lowest, highest)) continue;
                columns[found] = x;
                columnX[found] = blockX;
                columnZ[found++] = blockZ;
            }
            for (int y = 0; y < height; y++) for (int column = 0; column < found; column++) {
                long node = SectionPos.asLong(SectionPos.blockToSectionCoord(columnX[column]), area.minSectionY() + y, SectionPos.blockToSectionCoord(columnZ[column]));
                if (culling == null ? !comparisonNodes.contains(node)
                        : !culling.terrainSectionVisible(columnX[column] + 8, lowest + 16 * y, columnZ[column] + 8)) continue;
                selected.add(grid[slab + y * width + columns[column]]);
                nodes.add(node);
            }
        }
    }

    private void arrange(RotatingSectionStorage<RenderSection> sections) {
        width = 2 * sections.radius() + 1;
        height = sections.height();
        grid = new RenderSection[sections.size()];
        if (grid.length != width * width * height) throw new IllegalStateException("Unexpected arrangement of the game's sections");
        // Not with a loop over the storage: the iterator of the game leaves out the last section.
        sections.forEach(section -> grid[section.index] = section);
        for (var section : grid) if (section == null) throw new IllegalStateException("Unexpected numbering of the game's sections");
        columns = new int[width];
        columnX = new int[width];
        columnZ = new int[width];
        unions = new int[grid.length];
        unionId = 0;
    }

    /**
     * Extraction precedes this frame's uploaded projection. Use the previous rendered selection only for compilation.
     * The result is valid until the next call.
     */
    ObjectArrayList<RenderSection> includeForCompilation(LevelRenderer renderer, ObjectArrayList<RenderSection> visible) {
        if (world != Minecraft.getInstance().level || view != renderer.viewArea() || selected.isEmpty()) return visible;
        union.clear();
        union.addAll(visible);
        unionId++;
        for (int i = 0; i < visible.size(); i++) unions[visible.get(i).index] = unionId;
        lastAdded = 0;
        for (int i = 0; i < selected.size(); i++) {
            var section = selected.get(i);
            if (section.getSectionNode() != nodes.getLong(i) || unions[section.index] == unionId) continue;
            unions[section.index] = unionId;
            union.add(section);
            lastAdded++;
        }
        queued += lastAdded;
        return lastAdded == 0 ? visible : union;
    }

    boolean contains(RenderSection section) {
        int at = selected.indexOf(section);
        return at >= 0 && nodes.getLong(at) == section.getSectionNode();
    }

    /** The selected sections with terrain to draw; also finds {@link #blockEntities()}. Valid until the next call. */
    List<RenderSection> drawable() {
        current.clear();
        blockEntities.clear();
        for (int i = 0; i < selected.size(); i++) {
            var section = selected.get(i);
            if (!(section.getSectionMesh() instanceof CompiledSectionMesh mesh) || section.getSectionNode() != nodes.getLong(i)) continue;
            if (mesh.hasRenderableLayers()) current.add(section);
            if (!mesh.getRenderableBlockEntities().isEmpty()) blockEntities.add(mesh);
        }
        return current;
    }

    /** The meshes of selected sections that hold block entities, as of the last {@link #drawable()}. */
    List<CompiledSectionMesh> blockEntities() { return blockEntities; }

    /** Valid until the next call. */
    List<RenderSection> sections() {
        current.clear();
        for (int i = 0; i < selected.size(); i++) if (selected.get(i).getSectionNode() == nodes.getLong(i)) current.add(selected.get(i));
        return current;
    }

    Map<String, Integer> statistics() {
        return Map.of("loadedSections", loaded, "selectedSections", selected.size(),
                "lastShadowOnlySectionCount", lastAdded, "cumulativeShadowOnlySectionAdmissions", queued);
    }

    void clear() {
        world = null;
        view = null;
        selected.clear();
        nodes.clear();
        current.clear();
        union.clear();
        blockEntities.clear();
        grid = new RenderSection[0];
        unions = new int[0];
        loaded = queued = lastAdded = 0;
    }
}
