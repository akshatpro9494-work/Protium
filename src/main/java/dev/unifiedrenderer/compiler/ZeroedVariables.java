package dev.unifiedrenderer.compiler;

import java.util.ArrayDeque;
import java.util.regex.Pattern;

/**
 * Starts every plain variable at zero that the source declares without a value. Packs read such variables; OpenGL drivers
 * hand them a zero, SPIR-V leaves them undefined. The driver removes the starts that nothing reads.
 */
final class ZeroedVariables {
    private static final Pattern TYPE = Pattern.compile(
            "(?:(?:precise|highp|mediump|lowp)\\s+)*(float|double|u?int|bool|[biud]?vec[234]|d?mat[234](?:x[234])?)\\s+(?=[A-Za-z_])");
    private static final Pattern NAME = Pattern.compile("\\s*\\w+");
    private static final Pattern IGNORED = Pattern.compile("//[^\\n]*|/\\*.*?\\*/|(?<![^\\n])[ \\t]*#(?:\\\\\\r?\\n|[^\\n])*", Pattern.DOTALL);

    private ZeroedVariables() { }

    static String apply(String source) {
        // Comments and directives become blanks, so every position stays the same.
        var code = new StringBuilder(source);
        for (var ignored = IGNORED.matcher(source); ignored.find(); )
            for (int at = ignored.start(); at < ignored.end(); at++) code.setCharAt(at, ' ');

        var result = new StringBuilder(source.length() + 1024);
        // Whether each open brace holds statements; the others hold members or values.
        var bodies = new ArrayDeque<Boolean>();
        var type = TYPE.matcher(code);
        var name = NAME.matcher(code);
        int copied = 0, parentheses = 0;
        int last = -1; // Position of the last character that is not blank.
        for (int at = 0; at < code.length(); at++) {
            char c = code.charAt(at);
            if (Character.isWhitespace(c)) continue;
            boolean starts = last < 0 || ";{}".indexOf(code.charAt(last)) >= 0;
            if (starts && parentheses == 0 && !Boolean.FALSE.equals(bodies.peek()) && type.region(at, code.length()).lookingAt()) {
                for (int next = type.end(); name.region(next, code.length()).lookingAt(); next = at + 1) {
                    int named = name.end();
                    at = named;
                    while (at < code.length() && Character.isWhitespace(code.charAt(at))) at++;
                    if (at < code.length() && code.charAt(at) == '(') break; // A function.
                    if (at < code.length() && ",;".indexOf(code.charAt(at)) >= 0) {
                        result.append(source, copied, named).append(" = ").append(type.group(1)).append("(0)");
                        copied = named;
                    } else at = valueEnd(code, at);
                    if (at >= code.length() || code.charAt(at) == ';') break;
                }
                if (at >= code.length()) break;
                c = code.charAt(at);
            }
            switch (c) {
                case '(' -> parentheses++;
                case ')' -> parentheses--;
                case '{' -> bodies.push(last >= 0 && body(code, last, bodies.peek()));
                case '}' -> bodies.poll();
                default -> { }
            }
            last = at;
        }
        return result.append(source, copied, source.length()).toString();
    }

    /** The comma or semicolon after an array size or a value. */
    private static int valueEnd(CharSequence code, int at) {
        for (int depth = 0; at < code.length(); at++) {
            char c = code.charAt(at);
            if ("([{".indexOf(c) >= 0) depth++;
            else if (")]}".indexOf(c) >= 0) depth--;
            else if (depth == 0 && (c == ',' || c == ';')) break;
        }
        return at;
    }

    private static boolean body(CharSequence code, int before, Boolean parent) {
        char c = code.charAt(before);
        if (c == ')') return true;
        if (!Boolean.TRUE.equals(parent)) return false;
        if (";{}:".indexOf(c) >= 0) return true;
        int from = before;
        while (from > 0 && Character.isLetterOrDigit(code.charAt(from - 1))) from--;
        var word = code.subSequence(from, before + 1).toString();
        return word.equals("else") || word.equals("do");
    }
}
