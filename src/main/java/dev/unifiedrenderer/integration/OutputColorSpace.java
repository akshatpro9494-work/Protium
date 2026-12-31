package dev.unifiedrenderer.integration;

import java.util.Locale;

/**
 * The color space of the screen. Packs draw for sRGB; for any other screen the finished world image is converted. Iris leaves
 * that to a pack that says it can do it, and Complementary says so without doing it, so the renderer always does it itself.
 */
public enum OutputColorSpace {
    SRGB(.64, .33, .30, .60, .15, .06, White.D65, "curve(color, 12.92, 0.0031308, 1.055, 2.4)"),
    DCI_P3(.68, .32, .265, .69, .15, .06, White.DCI, "power(color, 2.6)"),
    DISPLAY_P3(.68, .32, .265, .69, .15, .06, White.D65, "curve(color, 12.92, 0.0031308, 1.055, 2.4)"),
    REC2020(.708, .292, .17, .797, .131, .046, White.D65, "curve(color, 4.5, 0.018, 1.099, 1.0 / 0.45)"),
    ADOBE_RGB(.64, .33, .21, .71, .15, .06, White.D65, "power(color, 2.2)");

    private enum White {
        D65(.3127, .3290), DCI(.314, .351);
        final double[] xyz;
        White(double x, double y) { xyz = xyz(x, y); }
    }

    public static final OutputColorSpace CURRENT = valueOf(dev.unifiedrenderer.settings.Setting.COLOR_SPACE.value().toUpperCase(Locale.ROOT));

    private static final double[][] BRADFORD = {{.8951, .2664, -.1614}, {-.7502, 1.7135, .0367}, {.0389, -.0685, 1.0296}};

    private final double[][] toXyz;
    private final White white;
    private final String encode;

    OutputColorSpace(double redX, double redY, double greenX, double greenY, double blueX, double blueY, White white, String encode) {
        this.white = white;
        this.encode = encode;
        double[] red = xyz(redX, redY), green = xyz(greenX, greenY), blue = xyz(blueX, blueY);
        var primaries = new double[3][];
        for (int i = 0; i < 3; i++) primaries[i] = new double[]{red[i], green[i], blue[i]};
        toXyz = multiply(primaries, diagonal(multiply(inverse(primaries), white.xyz)));
    }

    /** Linear sRGB to linear values of this space; white stays white. */
    double[][] fromSrgb() {
        double[] from = multiply(BRADFORD, SRGB.white.xyz), to = multiply(BRADFORD, white.xyz);
        var scale = diagonal(new double[]{to[0] / from[0], to[1] / from[1], to[2] / from[2]});
        var adapt = multiply(inverse(BRADFORD), multiply(scale, BRADFORD));
        return multiply(inverse(toXyz), multiply(adapt, SRGB.toXyz));
    }

    /** Converts the image at binding zero. */
    String fragment() {
        var matrix = new StringBuilder();
        for (double[] row : fromSrgb())
            matrix.append(matrix.isEmpty() ? "" : ", ").append(String.format(Locale.ROOT, "dot(color, vec3(%.9f, %.9f, %.9f))", row[0], row[1], row[2]));
        return """
                #version 450
                layout(binding = 0) uniform sampler2D image;
                layout(location = 0) out vec4 converted;
                vec3 power(vec3 color, float gamma) { return pow(color, vec3(1.0 / gamma)); }
                vec3 curve(vec3 color, float slope, float limit, float scale, float gamma) {
                    return mix(color * slope, scale * power(color, gamma) - (scale - 1.0), step(limit, color));
                }
                void main() {
                    vec4 texel = texelFetch(image, ivec2(gl_FragCoord.xy), 0);
                    vec3 color = mix(texel.rgb / 12.92, pow((texel.rgb + 0.055) / 1.055, vec3(2.4)), step(0.04045, texel.rgb));
                    color = clamp(vec3(%s), 0.0, 1.0);
                    converted = vec4(%s, texel.a);
                }
                """.formatted(matrix, encode);
    }

    private static double[] xyz(double x, double y) { return new double[]{x / y, 1, (1 - x - y) / y}; }

    private static double[][] diagonal(double[] values) {
        return new double[][]{{values[0], 0, 0}, {0, values[1], 0}, {0, 0, values[2]}};
    }

    private static double[] multiply(double[][] left, double[] right) {
        var result = new double[3];
        for (int row = 0; row < 3; row++)
            for (int i = 0; i < 3; i++) result[row] += left[row][i] * right[i];
        return result;
    }

    private static double[][] multiply(double[][] left, double[][] right) {
        var result = new double[3][3];
        for (int row = 0; row < 3; row++)
            for (int column = 0; column < 3; column++)
                for (int i = 0; i < 3; i++) result[row][column] += left[row][i] * right[i][column];
        return result;
    }

    private static double[][] inverse(double[][] m) {
        var result = new double[3][3];
        double determinant = 0;
        for (int i = 0; i < 3; i++) determinant += m[0][i] * (m[1][(i + 1) % 3] * m[2][(i + 2) % 3] - m[1][(i + 2) % 3] * m[2][(i + 1) % 3]);
        for (int row = 0; row < 3; row++)
            for (int column = 0; column < 3; column++) {
                int a = (column + 1) % 3, b = (column + 2) % 3, c = (row + 1) % 3, d = (row + 2) % 3;
                result[row][column] = (m[a][c] * m[b][d] - m[a][d] * m[b][c]) / determinant;
            }
        return result;
    }
}
