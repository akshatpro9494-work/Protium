package dev.unifiedrenderer.integration.plain;

import dev.unifiedrenderer.game.Terrain;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.renderpearl.api.pipeline.IndexType;
import dev.unifiedrenderer.integration.scene.QuadGroups;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.SectionCompiler;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;

/** What one built section needs to be drawn from small vertices. Belongs to the game's mesh of that section and lives as long. */
public final class PlainMesh {
    /** The game's builder results, and then its mesh, own the plain mesh. */
    public interface Owner {
        void unifiedRenderer$plain(PlainMesh mesh);
        PlainMesh unifiedRenderer$plain();
    }

    /** @param groups null when the quads are sorted by distance */
    record Layer(int quads, int packed, QuadGroups groups, IndexType indexType) {}

    static final ChunkSectionLayer[] LAYERS = ChunkSectionLayer.values();
    private static final ThreadLocal<PlainVertex.Scratch> SCRATCH = ThreadLocal.withInitial(PlainVertex.Scratch::new);

    final Layer[] layers = new Layer[LAYERS.length];
    /** In {@link PlainSections}, for the render thread. */
    int place = -1;
    volatile boolean gone;

    private PlainMesh() {}

    static PlainVertex.Scratch scratch() { return SCRATCH.get(); }

    public int place() { return place; }

    /** One that belongs to no section of the game. Its layers may be missing. */
    static PlainMesh of(Layer[] layers) {
        var mesh = new PlainMesh();
        System.arraycopy(layers, 0, mesh.layers, 0, layers.length);
        return mesh;
    }

    /** Packs the layers of {@code results}, or returns null when a block does not fit the small vertices. */
    static PlainMesh pack(SectionCompiler.Results results) {
        var scratch = SCRATCH.get();
        scratch.reset();
        var mesh = new PlainMesh();
        for (var entry : results.renderedLayers.entrySet()) {
            var layer = entry.getKey();
            MeshData data = entry.getValue();
            int quads = data.drawState().vertexCount() / 4;
            var groups = layer.translucent() ? null : new QuadGroups();
            int packed = PlainVertex.pack(MemoryUtil.memAddress(Terrain.vertices(data, layer)), quads, groups, scratch);
            if (packed < 0) return null;
            mesh.layers[layer.ordinal()] = new Layer(quads, packed, groups, data.drawState().indexType());
        }
        return mesh;
    }

    /** The packed vertices, for the thread that packed them and until it builds the next section. */
    public ByteBuffer vertices(ChunkSectionLayer layer) {
        var packed = layers[layer.ordinal()];
        return SCRATCH.get().view(packed.packed, packed.quads * PlainVertex.QUAD_BYTES + (packed.groups == null || !PlainTerrain.CLUSTERS ? 0 : PlainVertex.boxes(packed.quads)));
    }
}
