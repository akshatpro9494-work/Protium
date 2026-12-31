package dev.unifiedrenderer.integration;

import java.util.function.IntUnaryOperator;

/** Pixel rules for normal and specular maps. Pixels are RGBA bytes read as little-endian integers. */
final class MaterialMips {
    private static final IntUnaryOperator PLAIN = value -> 0;
    /** labPBR packs several meanings into one channel: green holds metals from 230 on, blue porosity up to 64, alpha 255 is "no glow". */
    private static final IntUnaryOperator[] LAB_SPECULAR = {PLAIN, value -> value < 230 ? 0 : value - 229, value -> value < 65 ? 0 : 1, value -> value < 255 ? 0 : 1};
    private static final IntUnaryOperator[] AVERAGE = {PLAIN, PLAIN, PLAIN, PLAIN};

    record Image(int[] pixels, int width, int height) {}

    private MaterialMips() {}

    /** The first frame of a picture that holds rows of them. */
    static Image first(Image source, int width, int height) {
        if (source.width() == width && source.height() == height) return source;
        var out = new int[width * height];
        for (int y = 0; y < height; y++) System.arraycopy(source.pixels(), y * source.width(), out, y * width, width);
        return new Image(out, width, height);
    }

    /** The next smaller level of an animated sprite's frames. */
    static Image half(Image source, boolean labSpecular) {
        var types = labSpecular ? LAB_SPECULAR : AVERAGE;
        int width = source.width() >> 1, height = source.height() >> 1;
        var in = source.pixels();
        var out = new int[width * height];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            int at = 2 * y * source.width() + 2 * x, below = at + source.width(), pixel = 0;
            for (int channel = 0; channel < 4; channel++) {
                int shift = 8 * channel;
                pixel |= blend(types[channel], in[at] >>> shift & 255, in[at + 1] >>> shift & 255, in[below] >>> shift & 255, in[below + 1] >>> shift & 255) << shift;
            }
            out[y * width + x] = pixel;
        }
        return new Image(out, width, height);
    }

    /** The mean of the values that share the most frequent meaning; a tie goes to the first. */
    private static int blend(IntUnaryOperator type, int a, int b, int c, int d) {
        if (type == PLAIN) return (a + b + c + d) / 4;
        int ta = type.applyAsInt(a), tb = type.applyAsInt(b), tc = type.applyAsInt(c), td = type.applyAsInt(d);
        int wanted = ta == tb || ta == tc ? ta : tc == td ? tc : ta == td || tb != tc && tb != td ? ta : tb;
        int sum = 0, count = 0;
        if (ta == wanted) { sum += a; count++; }
        if (tb == wanted) { sum += b; count++; }
        if (tc == wanted) { sum += c; count++; }
        if (td == wanted) { sum += d; count++; }
        return sum / count;
    }

    /** Whole enlargements keep the texels; everything else blends the four nearest ones. */
    static Image scaled(Image source, int width, int height) {
        if (source.width() == width && source.height() == height) return source;
        boolean whole = width % source.width() == 0 && height % source.height() == 0;
        float scaleX = (float) width / source.width(), scaleY = (float) height / source.height();
        var out = new int[width * height];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            float u = (x + 0.5f) / scaleX, v = (y + 0.5f) / scaleY;
            out[y * width + x] = whole ? source.pixels()[(int) v * source.width() + (int) u] : blended(source, u, v);
        }
        return new Image(out, width, height);
    }

    private static int blended(Image source, float u, float v) {
        int right = Math.round(u), low = Math.round(v);
        float fx = u + 0.5f - right, fy = v + 0.5f - low;
        int a = at(source, right - 1, low - 1), b = at(source, right, low - 1), c = at(source, right - 1, low), d = at(source, right, low), pixel = 0;
        for (int shift = 0; shift < 32; shift += 8)
            pixel |= Math.round((a >>> shift & 255) * (1 - fx) * (1 - fy) + (b >>> shift & 255) * fx * (1 - fy)
                    + (c >>> shift & 255) * (1 - fx) * fy + (d >>> shift & 255) * fx * fy) << shift;
        return pixel;
    }

    private static int at(Image source, int x, int y) {
        return source.pixels()[Math.clamp(y, 0, source.height() - 1) * source.width() + Math.clamp(x, 0, source.width() - 1)];
    }
}
