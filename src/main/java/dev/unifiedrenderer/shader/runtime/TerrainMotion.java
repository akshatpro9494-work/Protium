package dev.unifiedrenderer.shader.runtime;

import java.util.regex.Pattern;

/**
 * How far a pack's terrain shader moves the vertices it is given, read from its source. Faces that point away from the
 * camera can only be left out before drawing when it is known that the shader does not turn them back.
 *
 * @param known whether every movement in the shader is one this class knows; if not, nothing may be left out
 * @param tilt  the most that a face of a block that is not a solid cube can turn, as a slope; infinite when that is not known
 */
public record TerrainMotion(boolean known, float tilt) {
    public static final TerrainMotion UNKNOWN = new TerrainMotion(false, Float.POSITIVE_INFINITY);

    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL), LINES = Pattern.compile("(?m)^\\h*#.*$");
    private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*\\)\\s*\\{");
    private static final String START = "vec4position=gbufferModelViewInverse*gl_ModelViewMatrix*gl_Vertex;",
            END = "gl_Position=gl_ProjectionMatrix*gbufferModelView*position;";
    /**
     * What Complementary does with a position besides, all of it without turning a face of a solid cube: waves of plants, leaves
     * and lava, plants that the player pushes aside (within two blocks), the depth of iron bars and the jitter of the picture.
     */
    private static final Pattern HARMLESS = Pattern.compile("vertexPos=position\\.xyz;|DoWave\\(position\\.xyz,mat\\);"
            + "|vec3playerPosM=position\\.xyz\\+relativeEyePosition;|position\\.xyz=playerPosM-relativeEyePosition;"
            + "|gl_Position\\.z-=[0-9.]+;|gl_Position\\.xy=TAAJitter\\(gl_Position\\.xy,gl_Position\\.w\\);");
    /** What decides where a corner lands. Reading {@code gl_Vertex} elsewhere moves nothing. */
    private static final Pattern MOVED = Pattern.compile("gl_Position|(?<![A-Za-z_])position(?![A-Za-z_])");
    private static final Pattern STRENGTH = Pattern.compile("floatwavingIntensity=([0-9.]+)\\*mix\\(1\\.0,([0-9.]+)\\*0\\.01,rainFactor\\);");
    /** Slope per unit of strength. Two corners of a block differ by at most 0.13 blocks in the waves of plants and leaves. */
    private static final float TILT = 0.15f;

    /** @param vertex the preprocessed vertex shader */
    public static TerrainMotion of(String vertex) {
        String source = LINES.matcher(COMMENTS.matcher(vertex).replaceAll(" ")).replaceAll("");
        var main = MAIN.matcher(source);
        if (!main.find()) return UNKNOWN;
        String body = source.substring(main.end()).replaceAll("\\s+", "");
        if (!body.contains(START) || !body.contains(END)) return UNKNOWN;
        boolean waves = body.contains("DoWave(position.xyz,mat);");
        if (MOVED.matcher(HARMLESS.matcher(body.replace(START, "").replace(END, "")).replaceAll("")).find()) return UNKNOWN;
        if (!waves) return new TerrainMotion(true, 0);
        // The wind of MCWind swings leaves, chains and lanterns much further.
        var strength = STRENGTH.matcher(source.replaceAll("\\s+", ""));
        if (source.contains("DoWave_MCWIND") || !strength.find()) return new TerrainMotion(true, Float.POSITIVE_INFINITY);
        return new TerrainMotion(true, TILT * Float.parseFloat(strength.group(1)) * Math.max(1, Float.parseFloat(strength.group(2)) * 0.01f));
    }
}
