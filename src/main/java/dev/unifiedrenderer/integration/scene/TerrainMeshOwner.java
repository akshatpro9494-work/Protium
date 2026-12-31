package dev.unifiedrenderer.integration.scene;

/** Implemented only by the actual CompiledSectionMesh generation; never keyed by recycled section index. */
public interface TerrainMeshOwner {
    SceneTerrainInputs.MeshBinding unifiedRenderer$terrainInputs();
}
