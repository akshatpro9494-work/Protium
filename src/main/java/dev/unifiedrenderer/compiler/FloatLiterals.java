package dev.unifiedrenderer.compiler;

/**
 * Decimal constants as the exact value of the float they stand for. The SPIR-V compiler folds constant expressions in double from the
 * written digits, the reference OpenGL compiler in float, so 0.14 * 8.33333 ends one bit lower without this.
 */
final class FloatLiterals {
    private FloatLiterals() {}
    /** The same string when the number is an integer, a double, or already exact. */
    static String exact(String literal) {
        if (literal.length() > 1 && (literal.charAt(1) == 'x' || literal.charAt(1) == 'X')) return literal;
        boolean decimal = false;
        for (int i = 0; i < literal.length(); i++) {
            char c = literal.charAt(i);
            if (c == '.' || c == 'e' || c == 'E') decimal = true;
            else if (c == 'l' || c == 'L') return literal;
        }
        if (!decimal) return literal;
        char last = literal.charAt(literal.length() - 1);
        String digits = last == 'f' || last == 'F' ? literal.substring(0, literal.length() - 1) : literal;
        double value;
        try { value = Double.parseDouble(digits); } catch (NumberFormatException malformed) { return literal; }
        float single = (float) value;
        return single == value || Float.isInfinite(single) ? literal : Double.toString(single);
    }
}
