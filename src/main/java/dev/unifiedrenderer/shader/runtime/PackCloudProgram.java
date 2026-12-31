package dev.unifiedrenderer.shader.runtime;

import java.util.List;
import java.util.Map;

/** The pack's shader for the game's block clouds. */
public final class PackCloudProgram {
    /** What the pack asks for with {@code clouds} in shaders.properties. */
    public enum Style { GAME, FAST, FANCY }
    /** @param alphaReference fragments with no more alpha than this are left out */
    public record Compiled(PackTerrainSceneProgram.Compiled program, Style style, float alphaReference) {}

    /** The bytes of a face in the game's buffer, and the uniform with the color of all clouds. */
    public static final List<String> FACE = List.of("urCloudX", "urCloudZ", "urCloudSide");
    public static final String COLOR = "urCloudColor";

    private PackCloudProgram() {}

    /** Empty when the pack draws clouds itself. */
    static java.util.Optional<Style> style(Map<String, String> properties) {
        return switch (properties.getOrDefault("clouds", "default")) {
            case "off" -> java.util.Optional.empty();
            case "fast" -> java.util.Optional.of(Style.FAST);
            case "fancy" -> java.util.Optional.of(Style.FANCY);
            default -> java.util.Optional.of(Style.GAME);
        };
    }

    /** {@code alphaTest.gbuffers_clouds}, or what Iris uses without it. */
    static float alphaReference(Map<String, String> properties) {
        String test = properties.getOrDefault("alphaTest.gbuffers_clouds", "GREATER 0.1").strip();
        if (test.equals("off")) return -1;
        String[] words = test.split("\\s+");
        if (words.length != 2 || !words[0].equals("GREATER")) throw new IllegalArgumentException("Unsupported alpha test for clouds: " + test);
        return Float.parseFloat(words[1]);
    }

    /**
     * Unpacks a face where the pack reads its vertex. Side bits: 0 to 2 the direction, 4 seen from inside, 5 lit like the
     * top, 6 and 7 the lowest bits of z and x. A cloud is 12 by 4 by 12 blocks. Iris draws every face 80% opaque.
     */
    static final String DECLARATIONS = """
            in int urCloudX;
            in int urCloudZ;
            in int urCloudSide;
            uniform vec4 urCloudColor;
            vec4 urCloudVertex() {
                int corner = int[6](2, 0, 1, 0, 2, 3)[gl_VertexID]; // see QuadIndices
                if ((urCloudSide & 16) != 0) corner = 3 - corner;
                int side = urCloudSide & 7;
                bool turned = corner == 1 || corner == 2;
                vec3 at;
                if (side == 0) at = vec3(corner < 2, 0.0, turned);
                else if (side == 1) at = vec3(corner > 1, 1.0, turned);
                else if (side == 2) at = vec3(corner > 1, turned, 0.0);
                else if (side == 3) at = vec3(corner < 2, turned, 1.0);
                else if (side == 4) at = vec3(0.0, turned, corner < 2);
                else at = vec3(1.0, turned, corner > 1);
                ivec2 cell = ivec2(urCloudX * 2 + (urCloudSide >> 7 & 1), urCloudZ * 2 + (urCloudSide >> 6 & 1));
                return vec4((at + vec3(cell.x, 0, cell.y)) * vec3(12.0, 4.0, 12.0), 1.0);
            }
            vec3 urCloudNormal() {
                int side = urCloudSide & 7;
                float towards = (side & 1) == 0 ? -1.0 : 1.0;
                return side < 2 ? vec3(0.0, towards, 0.0) : side < 4 ? vec3(0.0, 0.0, towards) : vec3(towards, 0.0, 0.0);
            }
            vec4 urCloudTint() {
                int side = urCloudSide & 7;
                float shade = (urCloudSide & 32) != 0 || side == 1 ? 1.0 : side == 0 ? 0.7 : side < 4 ? 0.8 : 0.9;
                return vec4(vec3(shade), 0.8) * urCloudColor;
            }
            """;

    static String unpacked(String source) {
        return source.replaceAll("\\bgl_Vertex\\b", "urCloudVertex()").replaceAll("\\bgl_Normal\\b", "urCloudNormal()")
                .replaceAll("\\bgl_Color\\b", "urCloudTint()").replaceAll("\\bgl_MultiTexCoord0\\b", "vec4(0.0, 0.0, 0.0, 1.0)")
                .replaceAll("\\bgl_MultiTexCoord1\\b", "vec4(240.0, 240.0, 0.0, 1.0)");
    }
}
