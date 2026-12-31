package dev.unifiedrenderer.integration.scene;

/** Explicit ownership transfer on the inspected SectionCompiler.Results object. */
public interface TerrainResultsOwner {
    void unifiedRenderer$attachTerrainInputs(SceneTerrainInputs.CapturedMesh captured);
    SceneTerrainInputs.CapturedMesh unifiedRenderer$takeTerrainInputs();
}
