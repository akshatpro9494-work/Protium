package dev.unifiedrenderer.integration.scene;

import java.nio.ByteBuffer;

/**
 * Layout of terrain that stays in GPU memory: the 32-byte vertices of {@link TerrainReferenceInputs.Packed}, which the vertex
 * shader unpacks ({@code LegacyShaderTranslator.packedTerrain}). Vertices are section-local, so moving the camera rewrites
 * nothing: one instance-rate row per section carries its camera-relative offsets, its fade and the atlas's texture shrink.
 */
public final class ResidentTerrainLayout {
    public static final int VERTICES_PER_QUAD = 4, INDICES_PER_QUAD = 6;
    /** Position and flags (2 words), color, then texture, light with material, normal with tangent and midpoint (4 words), at_midBlock. */
    public static final int POSITION = 0, COLOR = 8, DATA = 12, MID_BLOCK = 28, STRIDE = TerrainReferenceInputs.PACKED_VERTEX_BYTES;
    public static final int QUAD_BYTES = VERTICES_PER_QUAD * STRIDE;
    /** Instance row: region offset (3 floats), section offset inside the region (3 floats), fade, texture shrink (2 floats). */
    public static final int REGION_OFFSET = 0, SECTION_OFFSET = 12, FADE = 24, TEXTURE_SHRINK = 28, INSTANCE_STRIDE = 36;

    private ResidentTerrainLayout() {}

    /** The row of a section given by its section coordinates. */
    public static void instance(ByteBuffer out, int x, int y, int z, LegacyTerrainPosition.Camera camera, float fade, float shrinkX, float shrinkY) {
        instance(out, x, y, z, 0, camera, fade, shrinkX, shrinkY);
    }

    /** @param shift blocks that the vertices start behind the corner of the section, to the east and south */
    public static void instance(ByteBuffer out, int x, int y, int z, int shift, LegacyTerrainPosition.Camera camera, float fade, float shrinkX, float shrinkY) {
        out.putFloat(LegacyTerrainPosition.regionOffset((x << 4) + shift, camera.x()))
                .putFloat(LegacyTerrainPosition.regionOffset(y << 4, camera.y()))
                .putFloat(LegacyTerrainPosition.regionOffset((z << 4) + shift, camera.z()))
                .putFloat(-camera.x().fraction()).putFloat(-camera.y().fraction()).putFloat(-camera.z().fraction()).putFloat(fade).putFloat(shrinkX).putFloat(shrinkY);
    }

    /** Row for geometry that is already camera relative, such as shadow models. */
    public static void identity(ByteBuffer out) {
        for (int i = 0; i < 6; i++) out.putFloat(0);
        out.putFloat(1).putFloat(0).putFloat(0);
    }

    /**
     * The next packed vertex as the pack's shader sees it, on the CPU, for the recorded replays and proofs.
     *
     * @param scene also the tangent and the fade, which only the main view reads
     */
    public static void expand(ByteBuffer packed, ByteBuffer out, LegacyTerrainPosition.Vec3 region, LegacyTerrainPosition.Vec3 section,
                              float shrinkX, float shrinkY, boolean scene, float fade) {
        int high = packed.getInt(), low = packed.getInt(), color = packed.getInt(), texture = packed.getInt(), light = packed.getInt();
        int basis = packed.getInt(), midpoint = packed.getInt(), midBlock = packed.getInt();
        for (int axis = 0; axis < 3; axis++) {
            float local = LegacyTerrainPosition.decodeAxis(high & TerrainReferenceInputs.POSITION_BITS, low, axis * 10);
            float regionOffset = axis == 0 ? region.x() : axis == 1 ? region.y() : region.z();
            out.putFloat((local + regionOffset) + (axis == 0 ? section.x() : axis == 1 ? section.y() : section.z()));
        }
        out.putFloat(1);
        attributes(out, color, texture, light, basis, (high & TerrainReferenceInputs.POSITIVE_HANDEDNESS) != 0, midpoint,
                (light >>> 16) - 1, (high & TerrainReferenceInputs.FLUID) != 0, midBlock, shrinkX, shrinkY, scene, fade);
    }

    /** Everything after the position. {@code light} may carry other data above its 16 bits. */
    public static void attributes(ByteBuffer out, int color, int texture, int light, int basis, boolean positiveHandedness, int midpoint,
                                  int materialId, boolean fluid, int midBlock, float shrinkX, float shrinkY, boolean scene, float fade) {
        int u = texture & 65535, v = texture >>> 16;
        vec4(out, TerrainAttributeCodec.textureCoordinate(u) + TerrainAttributeCodec.textureBias(u) * shrinkX,
                TerrainAttributeCodec.textureCoordinate(v) + TerrainAttributeCodec.textureBias(v) * shrinkY, 0, 1);
        vec4(out, light & 255, light >>> 8 & 255, 0, 1);
        vec4(out, (color & 255) / 255f, (color >>> 8 & 255) / 255f, (color >>> 16 & 255) / 255f, (color >>> 24) / 255f);
        var decoded = TerrainAttributeCodec.decodeBasis(basis, positiveHandedness);
        out.putFloat(decoded.normal().x()).putFloat(decoded.normal().y()).putFloat(decoded.normal().z());
        vec4(out, materialId, fluid ? 1 : 0, 0, 1);
        vec4(out, TerrainAttributeCodec.midpointU(midpoint), TerrainAttributeCodec.midpointV(midpoint), 0, 1);
        var mid = TerrainAttributeCodec.decodeMidBlock(midBlock);
        vec4(out, mid.x(), mid.y(), mid.z(), mid.w());
        if (!scene) return;
        var tangent = decoded.tangent();
        vec4(out, tangent.x(), tangent.y(), tangent.z(), tangent.w());
        out.putFloat(fade);
    }

    private static void vec4(ByteBuffer out, float x, float y, float z, float w) {
        out.putFloat(x).putFloat(y).putFloat(z).putFloat(w);
    }
}
