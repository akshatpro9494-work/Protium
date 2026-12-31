package dev.unifiedrenderer.integration.scene;

import dev.unifiedrenderer.integration.rays.BlockCells;
import dev.unifiedrenderer.shader.runtime.ReflectionGridRule;
import dev.unifiedrenderer.integration.GraphicsStorageFeatures;
import dev.unifiedrenderer.integration.RenderMode;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Immutable reference vertex words retained beside an actual, byte-verified terrain mesh generation. */
public final class ShadowTerrainMesh {
    private static final boolean RECONSTRUCT_FLUID_BACKS = !Boolean.getBoolean("unifiedrenderer.shadowRasterWithoutReconstructedBacks");
    private final TerrainMeshInputs.Generation generation;
    private final SelectedSceneInputConfig.Config selection;
    private Map<TerrainMeshInputs.Layer, byte[]> packed;
    private static final boolean CAPTURE_SCENE = System.getProperty("unifiedrenderer.terrainHistoryReplaySha256") != null
            || RenderMode.CURRENT.rendersNatively();
    private static final byte[] NO_BOXES = {};
    private static final int[] NO_CELLS = {};
    private Map<TerrainMeshInputs.Layer, byte[]> scene;
    private boolean released;
    private final Map<TerrainMeshInputs.Layer, Integer> nativeQuads, packedQuads, sceneQuads;
    private final Map<TerrainMeshInputs.Layer, QuadGroups> sceneGroups;
    private Map<TerrainMeshInputs.Layer, byte[]> sceneBoxes;
    private int[] cells;

    private ShadowTerrainMesh(TerrainMeshInputs.Generation generation, SelectedSceneInputConfig.Config selection,
                              Map<TerrainMeshInputs.Layer, byte[]> packed, Map<TerrainMeshInputs.Layer, byte[]> scene,
                              Map<TerrainMeshInputs.Layer, Integer> nativeQuads, Map<TerrainMeshInputs.Layer, QuadGroups> sceneGroups,
                              Map<TerrainMeshInputs.Layer, byte[]> sceneBoxes, int[] cells) {
        this.cells = cells;
        this.generation = generation;
        this.selection = selection;
        this.packed = Map.copyOf(packed);
        this.scene = Map.copyOf(scene);
        this.nativeQuads = Map.copyOf(nativeQuads);
        this.sceneGroups = Map.copyOf(sceneGroups);
        this.sceneBoxes = Map.copyOf(sceneBoxes);
        packedQuads = quads(packed);
        sceneQuads = quads(scene);
    }

    private static Map<TerrainMeshInputs.Layer, Integer> quads(Map<TerrainMeshInputs.Layer, byte[]> layers) {
        var result = new EnumMap<TerrainMeshInputs.Layer, Integer>(TerrainMeshInputs.Layer.class);
        layers.forEach((layer, bytes) -> result.put(layer, bytes.length / (4 * TerrainReferenceInputs.PACKED_VERTEX_BYTES)));
        return Map.copyOf(result);
    }

    static ShadowTerrainMesh prepare(TerrainMeshInputs.Packet packet) { return prepare(packet, null); }

    /** @param placement null for a section of the game. Other terrain casts no shadows, and reflections do not search it. */
    static ShadowTerrainMesh prepare(TerrainMeshInputs.Packet packet, FarPlacement placement) {
        boolean near = placement == null;
        var selection = SceneInputSession.current().orElseThrow();
        var policy = new TerrainReferenceInputs.Policy(selection.separateAo(), selection.oldLighting(), selection.ambientOcclusionLevel());
        var generation = near ? packet.generation() : new TerrainMeshInputs.Generation(packet.generation().worldEpoch(), packet.generation().generation(),
                placement.sectionX(), placement.sectionY(), placement.sectionZ());
        var work = new TerrainReferenceInputs.Work(placement);
        TerrainLightInterpolation.Evaluator evaluator = null;
        var materials = List.of(new IdentityHashMap<TerrainMeshInputs.State, Integer>(), new IdentityHashMap<TerrainMeshInputs.State, Integer>());
        var packed = new EnumMap<TerrainMeshInputs.Layer, byte[]>(TerrainMeshInputs.Layer.class);
        var scene = new EnumMap<TerrainMeshInputs.Layer, byte[]>(TerrainMeshInputs.Layer.class);
        var nativeQuads = new EnumMap<TerrainMeshInputs.Layer, Integer>(TerrainMeshInputs.Layer.class);
        var sceneGroups = new EnumMap<TerrainMeshInputs.Layer, QuadGroups>(TerrainMeshInputs.Layer.class);
        var sceneBoxes = new EnumMap<TerrainMeshInputs.Layer, byte[]>(TerrainMeshInputs.Layer.class);
        TerrainClusters clusters = null;
        var cells = near && selection.reflectionGrid().known() ? new BlockCells() : null;
        for (var layer : TerrainMeshInputs.Layer.values()) {
            var quads = near || placement.scale() == 1 ? packet.quads(layer)
                    : packet.quads(layer).stream().filter(quad -> placement.holds(quad.context().blockX(), quad.context().blockZ())).toList();
            nativeQuads.put(layer, quads.size());
            int extraBacks = 0;
            boolean sceneOnly = false;
            if (near) for (var quad : quads) {
                var face = quad.lightingInputs().orElseThrow().fluidFace().orElse(null);
                if (face == null) continue;
                if (RECONSTRUCT_FLUID_BACKS && face.needsShadowBack()) extraBacks++;
                sceneOnly |= !face.includedInShadow();
            }
            var sceneData = !near || CAPTURE_SCENE && (layer != TerrainMeshInputs.Layer.TRANSLUCENT
                    || dev.unifiedrenderer.integration.RenderMode.feature("unifiedrenderer.persistentOverworldWater")) ? allocateLayer(quads.size()) : null;
            // Most layers are the same for both passes; one array then serves both.
            var data = sceneData != null && !sceneOnly && extraBacks == 0 ? null : allocateLayer(Math.addExact(quads.size(), extraBacks));
            // Water keeps its order: the game sorts it.
            var groups = sceneData == null || quads.isEmpty() || layer == TerrainMeshInputs.Layer.TRANSLUCENT ? null : new QuadGroups();
            if (groups != null && clusters == null) clusters = new TerrainClusters(dev.unifiedrenderer.compiler.TerrainMeshShader.CLUSTER_QUADS);
            int[] places = groups == null ? null : arrange(quads, groups, clusters, work);
            int index = 0;
            for (var quad : quads) {
                if (places != null) sceneData.position(places[index++] * 4 * TerrainReferenceInputs.PACKED_VERTEX_BYTES);
                var lighting = quad.lightingInputs().orElseThrow();
                var fluidFace = lighting.fluidFace().orElse(null);
                if (sceneData == null && fluidFace != null && !fluidFace.includedInShadow()) continue;
                // The faces of a block follow each other.
                if (evaluator == null) evaluator = new TerrainLightInterpolation.Evaluator(lighting.neighborhood(), selection.ambientOcclusionLevel());
                else evaluator.move(lighting.neighborhood());
                // The capture gives equal blocks the same description.
                var context = quad.context();
                int material = materials.get(context.sourceKind() == TerrainMeshInputs.SourceKind.FLUID ? 1 : 0).computeIfAbsent(context.materialState(),
                        unused -> SceneInputSession.resolve(context).resolution().materialId());
                if (cells != null && layer != TerrainMeshInputs.Layer.TRANSLUCENT) {
                    quad.corners(work);
                    reflect(cells, selection.reflectionGrid().ask(material, work.up()), context, fluidFace == null && lighting.neighborhood().center().solidRender());
                } else quad.corners(work);
                // Sodium lights the corners of a water side in another order than the game emits them.
                boolean side = fluidFace != null && fluidSide(fluidFace);
                if (side) work.mirrorU();
                work.pack(context, lighting, material, policy, evaluator, side ? 1 : 0);
                // Water and lava alike. The native sort indexes the same four vertices per quad, so rotating
                // within that slot changes the diagonal and preserves winding and draw order.
                int first = fluidFace == null ? 0 : fluidReferenceFirstVertex(fluidFace);
                if (sceneData != null) work.write(sceneData, first);
                if (data == null || fluidFace != null && !fluidFace.includedInShadow()) continue;
                work.write(data, first);
                if (RECONSTRUCT_FLUID_BACKS && fluidFace != null && fluidFace.needsShadowBack()) {
                    // Only the top of a fluid gets a back, so its texture was not mirrored above.
                    work.reverse();
                    work.pack(context, lighting.shadowBack(), material, policy, evaluator, 0);
                    work.write(data, fluidTopFirstVertex(fluidFace.front(), true));
                }
            }
            byte[] shadowBytes = data == null ? sceneData.array() : data.hasRemaining() ? Arrays.copyOf(data.array(), data.position()) : data.array();
            packed.put(layer, shadowBytes);
            if (sceneData != null) scene.put(layer, sceneData.array());
            if (groups != null) {
                sceneGroups.put(layer, groups);
                if (GraphicsStorageFeatures.meshShaders()) sceneBoxes.put(layer, clusters.boxes());
            }
        }
        if (SceneInputSession.current().orElse(null) != selection) throw new IllegalStateException("Selected terrain pack changed during mesh capture");
        return new ShadowTerrainMesh(generation, selection, packed, scene, nativeQuads, sceneGroups, sceneBoxes, cells == null ? NO_CELLS : cells.faces());
    }

    /** @param answer of the pack's rule for a face, {@code full} whether its block fills the cell */
    private static void reflect(BlockCells cells, int answer, TerrainMeshInputs.Context context, boolean full) {
        if (answer == ReflectionGridRule.NEVER) return;
        int x = context.blockX() & 15, y = context.blockY() & 15, z = context.blockZ() & 15, stored = answer & 3;
        boolean below = (answer & ReflectionGridRule.BELOW) != 0, maybe = (answer & ReflectionGridRule.MAYBE_BELOW) != 0;
        // A full block stands in the grid as soon as one of its faces does; a ray that finds none there is no harm.
        int kind = full ? BlockCells.SURE : stored == ReflectionGridRule.ALWAYS && !maybe ? BlockCells.HOLEY : BlockCells.OPEN;
        if (!below) cells.add(x, y, z, kind);
        if (below || maybe) cells.add(x, y - 1, z, full ? BlockCells.OPEN : kind);
    }

    /** @return where each quad goes */
    private static int[] arrange(List<TerrainMeshInputs.Quad> quads, QuadGroups groups, TerrainClusters clusters, TerrainReferenceInputs.Work work) {
        clusters.clear();
        for (var quad : quads) {
            quad.corners(work);
            // The front of a fluid may be the back of the quad that the game emits.
            boolean fluid = quad.context().sourceKind() == TerrainMeshInputs.SourceKind.FLUID;
            work.group(groups, clusters, fluid, !fluid && quad.lightingInputs().orElseThrow().neighborhood().center().solidRender());
        }
        groups.seal();
        return clusters.places();
    }

    static ByteBuffer allocateLayer(int quads) {
        if (quads < 0) throw new IllegalArgumentException("Negative shadow quad count");
        return ByteBuffer.allocate(Math.multiplyExact(quads, 4 * TerrainReferenceInputs.PACKED_VERTEX_BYTES)).order(ByteOrder.LITTLE_ENDIAN);
    }

    static <T> List<T> reversedFluidWinding(List<T> front) {
        if (front.size() != 4) throw new IllegalArgumentException("Expected four ordered fluid vertices");
        return List.of(front.get(0), front.get(3), front.get(2), front.get(1));
    }

    static int fluidReferenceFirstVertex(TerrainLightingSnapshot.FluidFace face) {
        if (face.lightFace().equals("UP")) return fluidTopFirstVertex(face.front(), face.reversed());
        // The native front starts with its two top corners. The reference mesh
        // starts at the second top corner and follows with the bottom of that edge.
        return fluidSide(face) ? (face.reversed() ? 3 : 1) : 0;
    }

    private static boolean fluidSide(TerrainLightingSnapshot.FluidFace face) {
        return !face.lightFace().equals("UP") && !face.lightFace().equals("DOWN");
    }

    /** Preserve the reference fluid surface's triangle split before the pack waves its vertices. */
    static int fluidTopFirstVertex(List<TerrainLightingSnapshot.ModelPoint> front, boolean reversed) {
        // The captured front order is NW, SW, SE, NE. The reverse keeps NW first.
        float nw = front.get(0).y(), sw = front.get(1).y(), se = front.get(2).y(), ne = front.get(3).y();
        boolean aligned = Math.abs(ne - nw) <= 0.011f && Math.abs(nw - se) <= 0.011f
                && Math.abs(se - sw) <= 0.011f && Math.abs(sw - ne) <= 0.011f;
        boolean alternate = aligned || outside(ne, nw, se) || outside(sw, nw, se);
        return alternate ? (reversed ? 1 : 3) : 0;
    }

    private static boolean outside(float corner, float a, float b) {
        return corner > Math.max(a,b) || corner < Math.min(a,b);
    }

    public TerrainMeshInputs.Generation generation() { return generation; }
    int nativeQuadCount(TerrainMeshInputs.Layer layer) { return nativeQuads.get(layer); }
    /** Whether there is nothing to draw in the main view. */
    public boolean empty() {
        for (var layer : TerrainMeshInputs.Layer.values()) if (sceneQuadCount(layer) != 0) return false;
        return true;
    }

    public int quadCount(TerrainMeshInputs.Layer layer) { return packedQuads.get(layer); }
    public int sceneQuadCount(TerrainMeshInputs.Layer layer) { return sceneQuads.getOrDefault(layer, 0); }
    /** How the quads of the main view are ordered, or null when they are not. */
    public QuadGroups sceneGroups(TerrainMeshInputs.Layer layer) { return sceneGroups.get(layer); }
    /** The boxes around the clusters of the main view, empty when it has none. */
    public byte[] sceneBoxes(TerrainMeshInputs.Layer layer) { return sceneBoxes.getOrDefault(layer, NO_BOXES); }
    /** True when the shadow and scene passes draw the same vertices. */
    public boolean sharesScene(TerrainMeshInputs.Layer layer) { return packed.get(layer) == scene.get(layer); }

    /** Drops the vertices once they live in GPU memory; the counts stay. Render thread only. */
    public void releaseVertices() { packed = scene = sceneBoxes = Map.of(); cells = NO_CELLS; released = true; }
    /** Which blocks the pack's reflections find. */
    public ReflectionGridRule reflectionGrid() { return selection.reflectionGrid(); }
    /** Faces of {@link BlockCells}, for reflections. */
    public int[] cells() { return cells; }
    public boolean released() { return released; }

    public ByteBuffer sceneVertices(TerrainMeshInputs.Layer layer) {
        if (SceneInputSession.current().orElse(null) != selection || !scene.containsKey(layer))
            throw new IllegalStateException("Selected scene terrain mesh unavailable");
        return ByteBuffer.wrap(scene.get(layer)).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
    }

    public ByteBuffer vertices(TerrainMeshInputs.Layer layer) {
        if (SceneInputSession.current().orElse(null) != selection || !packed.containsKey(layer))
            throw new IllegalStateException("Selected shadow terrain mesh pack expired or its vertices were released");
        return ByteBuffer.wrap(packed.get(layer)).asReadOnlyBuffer().order(ByteOrder.LITTLE_ENDIAN);
    }
}
