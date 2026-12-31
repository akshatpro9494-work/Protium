package dev.unifiedrenderer.compiler;

import java.util.regex.Pattern;

/**
 * Packs make random numbers from a place with {@code fract(sin(dot(place, vec2(a, b))) * big)}. From 1.12 on Iris answers
 * such a call with an integer hash of the place, which puts the stars and the grain of textures elsewhere. Here it is the
 * same numbers: the bits of the place go through one step of the PCG generator (M. E. O'Neill, RXS-M-XS).
 */
final class SineRandom {
    private static final String NAME = "protium_random";
    private static final String FUNCTION = """
            float protium_random(vec2 place) {
                uvec2 bits = floatBitsToUint(place);
                uint state = (bits.x * 3266489917u + bits.y) * 747796405u + 2891336453u;
                state = (state >> 15u ^ state) * 277803737u;
                return float(state >> 22u ^ state) / 4294967296.0;
            }
            """;
    private static final String NUMBER = "\\s*([-+]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?)[fF]?\\s*";
    /** The translator may already have put its own function in the place of dot. */
    private static final Pattern START = Pattern.compile("\\bfract\\s*\\(\\s*sin\\s*\\(\\s*(?:urTranslator_)?dot\\s*\\(");
    private static final Pattern END = Pattern.compile(",\\s*vec2\\s*\\(" + NUMBER + "," + NUMBER + "\\)\\s*\\)\\s*\\)\\s*\\*" + NUMBER + "\\)");
    /** Everything up to the last line that has to stand before the first function. */
    private static final Pattern HEAD = Pattern.compile("\\A(?:.*\\n)?[ \\t]*#[ \\t]*(?:version|extension)\\b[^\\n]*\\n", Pattern.DOTALL);

    private SineRandom() {}

    static String replace(String source) {
        var start = START.matcher(source);
        if (!start.find()) return source;
        var end = END.matcher(source);
        var result = new StringBuilder(source.length() + FUNCTION.length());
        int copied = 0;
        do {
            int comma = argumentEnd(source, start.end());
            // A factor this small is a wave and not a random number.
            if (!end.region(comma, source.length()).lookingAt() || !(Double.parseDouble(end.group(3)) > 100)) continue;
            result.append(source, copied, start.start()).append(NAME).append('(').append(source, start.end(), comma).append(')');
            copied = end.end();
        } while (start.find(Math.max(copied, start.end())));
        if (copied == 0) return source;
        result.append(source, copied, source.length());
        var head = HEAD.matcher(result);
        return result.insert(head.find() ? head.end() : 0, FUNCTION).toString();
    }

    private static int argumentEnd(String source, int at) {
        for (int depth = 0; at < source.length(); at++) {
            char c = source.charAt(at);
            if (c == '(' || c == '[') depth++;
            else if (c == ')' || c == ']') { if (depth-- == 0) break; }
            else if (c == ',' && depth == 0) break;
        }
        return at;
    }
}
