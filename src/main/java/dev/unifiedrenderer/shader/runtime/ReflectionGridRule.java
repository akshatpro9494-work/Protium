package dev.unifiedrenderer.shader.runtime;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Which blocks a shader pack puts into the grid that its reflections search. The pack decides that for each face in its shadow
 * vertex shader, by the material and a few things known only on the graphics card. This follows the code of that function with
 * what is known and keeps track of what is not, so its answer for a face is never, maybe or always.
 *
 * <p>Thread safe.
 */
public final class ReflectionGridRule {
    /** For packs without such a grid, or one that is filled in another way. */
    public static final ReflectionGridRule NONE = new ReflectionGridRule(null, 0, 0);
    public static final int NEVER = 0, MAYBE = 1, ALWAYS = 2;
    /** Added to the answer when the block goes into the cell below, or may. */
    public static final int BELOW = 4, MAYBE_BELOW = 8;

    private static final Pattern FUNCTION = Pattern.compile("void\\s+UpdateSceneVoxelMap\\s*\\(\\s*int\\s+mat\\s*,\\s*vec3\\s+normal\\s*,\\s*vec3\\s+position\\s*\\)\\s*\\{");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z_]\\w*|(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?[uUfF]?|&&|\\|\\||[=!<>+\\-*/%]=|\\+\\+|--|\\S");
    /** The place of a block, as our own cells have it. */
    private static final String[] KNOWN = {"vec3viewPos=mat3(gl_ModelViewMatrix)*(gl_Vertex.xyz+at_midBlock.xyz/64.0)+gl_ModelViewMatrix[3].xyz;",
            "vec3scenePos=mat3(shadowModelViewInverse)*viewPos+shadowModelViewInverse[3].xyz;", "vec3voxelPos=playerToSceneVoxel(scenePos);"};
    private static final int MATERIALS = 1 << 16;

    private static final Pattern SIZE = Pattern.compile("const\\s+ivec3\\s+sceneVoxelVolumeSize\\s*=\\s*ivec3\\s*\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)\\s*;");

    /** Blocks from the middle of the grid, which is at the camera, to its sides, and up or down. */
    public final int reach, reachUp;
    private final List<String> code;
    /** The answers for a material and whether the face looks up, plus one; 0 until somebody asked. */
    private final byte[] answers;

    private ReflectionGridRule(List<String> code, int reach, int reachUp) {
        this.code = code;
        this.reach = reach;
        this.reachUp = reachUp;
        answers = code == null ? null : new byte[2 * MATERIALS];
    }

    /** @param shadowVertex the preprocessed shadow vertex shader */
    public static ReflectionGridRule read(String shadowVertex) {
        var function = FUNCTION.matcher(shadowVertex);
        var size = SIZE.matcher(shadowVertex);
        if (!function.find() || !size.find()) return NONE;
        String text = shadowVertex.substring(function.end() - 1).replaceAll("//[^\\n]*|/\\*(?s:.*?)\\*/", " ");
        var code = new ArrayList<String>();
        var tokens = TOKEN.matcher(text);
        int depth = 0;
        while (tokens.find()) {
            String token = tokens.group();
            code.add(token);
            if (token.equals("{")) depth++;
            else if (token.equals("}") && --depth == 0) break;
        }
        String dense = String.join("", code);
        for (String known : KNOWN) if (!dense.contains(known)) return NONE;
        var rule = new ReflectionGridRule(List.copyOf(code), Math.max(Integer.parseInt(size.group(1)), Integer.parseInt(size.group(3))) / 2, Integer.parseInt(size.group(2)) / 2);
        try { rule.follow(1, true); }
        catch (IllegalArgumentException unknown) { return NONE; }
        return rule;
    }

    public boolean known() { return code != null; }

    /** @param up whether the face looks up, by more than half of its normal */
    public int ask(int material, boolean up) {
        int at = (material & MATERIALS - 1) * 2 + (up ? 1 : 0);
        int answer = answers[at];
        if (answer != 0) return answer - 1;
        // Two threads that ask at once find the same.
        answer = follow(material, up);
        answers[at] = (byte) (answer + 1);
        return answer;
    }

    private int follow(int material, boolean up) {
        var walk = new Walk(code, material, up);
        walk.statement(true, true);
        return walk.stored == NEVER ? NEVER : walk.stored | walk.below;
    }

    /** A number, or a range of numbers. */
    private record Number(double low, double high) {
        static Number of(double value) { return new Number(value, value); }
        boolean single() { return low == high; }
    }

    /** One pass through the code. A value is a {@link Number}, a {@link Boolean}, or null when it is not known. */
    private static final class Walk {
        private final List<String> code;
        private final Map<String, Object> values = new HashMap<>();
        private int at;
        /** Whether this point is reached: always, maybe or never. */
        private int alive = ALWAYS;
        int stored = NEVER, below;

        Walk(List<String> code, int material, boolean up) {
            this.code = code;
            values.put("mat", Number.of(material));
            values.put("normal.y", up ? new Number(Math.nextUp(0.5), 1) : new Number(-1, 0.5));
            values.put("voxelPos.y", Number.of(0));
            values.put("true", true);
            values.put("false", false);
        }

        private String peek() { return at < code.size() ? code.get(at) : ""; }
        private boolean accept(String token) {
            if (!peek().equals(token)) return false;
            at++;
            return true;
        }
        private void expect(String token) { if (!accept(token)) throw new IllegalArgumentException("Expected " + token + " but found " + peek()); }

        /** @param run false to pass over it, {@code sure} false when it may not be reached */
        void statement(boolean run, boolean sure) {
            if (accept("{")) {
                while (!accept("}")) {
                    if (at >= code.size()) throw new IllegalArgumentException("The function does not end");
                    statement(run && alive != NEVER, sure);
                }
            } else if (accept("if")) {
                expect("(");
                Object condition = or();
                expect(")");
                boolean known = condition instanceof Boolean;
                statement(run && !Boolean.FALSE.equals(condition), sure && known);
                if (accept("else")) statement(run && !Boolean.TRUE.equals(condition), sure && known);
            } else if (accept("return")) {
                expect(";");
                if (run) alive = sure ? NEVER : Math.min(alive, MAYBE);
            } else simple(run, sure);
        }

        /** A declaration, an assignment or a call. */
        private void simple(boolean run, boolean sure) {
            int start = at, depth = 0;
            for (; ; at++) {
                String token = peek();
                if (token.isEmpty()) throw new IllegalArgumentException("A statement does not end");
                if (token.matches("for|while|do|switch|discard")) throw new IllegalArgumentException("Unknown statement " + token);
                if (token.equals("(")) depth++;
                else if (token.equals(")")) depth--;
                else if (token.equals(";") && depth == 0) break;
            }
            int end = at++;
            if (!run) return;
            String first = code.get(start);
            if (code.get(start + 1).equals("(")) {
                if (first.equals("imageStore") && code.get(start + 2).equals("wsr_img")) {
                    if (!String.join("", code.subList(start, end)).startsWith("imageStore(wsr_img,ivec3(voxelPos),")) throw new IllegalArgumentException("Another place");
                    stored = Math.max(stored, sure ? alive : MAYBE);
                    var shift = values.get("voxelPos.y");
                    below = shift instanceof Number number && number.single() ? number.low() == 0 ? 0 : number.low() == -1 ? BELOW : fail() : MAYBE_BELOW;
                }
                return;
            }
            // "type name = value" or "name[.part] op value"
            int name = code.get(start + 1).matches("[A-Za-z_]\\w*") ? start + 1 : start, operator = name + 1;
            String target = code.get(name);
            if (code.get(operator).equals(".")) {
                target += "." + code.get(operator + 1);
                operator += 2;
            }
            if (target.equals("voxelPos") && name == start || target.startsWith("voxelPos.") && !target.equals("voxelPos.y") || target.equals("mat"))
                throw new IllegalArgumentException("The place or the material changes");
            if (operator >= end) return;
            String kind = code.get(operator);
            int after = at;
            at = operator + 1;
            Object value = or(), old = values.get(target);
            if (at != end) value = null;
            at = after;
            if (kind.length() == 2 && value instanceof Number right && old instanceof Number left) value = arithmetic(kind.substring(0, 1), left, right);
            else if (!kind.equals("=")) value = null;
            values.put(target, sure || java.util.Objects.equals(value, old) ? value : null);
        }

        private static int fail() { throw new IllegalArgumentException("The block goes somewhere else"); }

        private Object or() {
            Object value = and();
            while (accept("||")) {
                Object next = and();
                value = Boolean.TRUE.equals(value) || Boolean.TRUE.equals(next) ? (Object) true
                        : Boolean.FALSE.equals(value) && Boolean.FALSE.equals(next) ? (Object) false : null;
            }
            if (!accept("?")) return value;
            Object yes = or();
            expect(":");
            Object no = or();
            return value instanceof Boolean known ? known ? yes : no : null;
        }

        private Object and() {
            Object value = compare();
            while (accept("&&")) {
                Object next = compare();
                value = Boolean.FALSE.equals(value) || Boolean.FALSE.equals(next) ? (Object) false
                        : Boolean.TRUE.equals(value) && Boolean.TRUE.equals(next) ? (Object) true : null;
            }
            return value;
        }

        private Object compare() {
            Object left = sum();
            while (peek().matches("==|!=|<|>|<=|>=")) {
                String kind = code.get(at++);
                Object right = sum();
                left = left instanceof Number a && right instanceof Number b ? compare(kind, a, b) : null;
            }
            return left;
        }

        private static Object compare(String kind, Number a, Number b) {
            return switch (kind) {
                case "<" -> a.high < b.low ? (Object) true : a.low >= b.high ? (Object) false : null;
                case "<=" -> a.high <= b.low ? (Object) true : a.low > b.high ? (Object) false : null;
                case ">" -> compare("<", b, a);
                case ">=" -> compare("<=", b, a);
                case "==" -> a.single() && b.single() ? (Object) (a.low == b.low) : a.high < b.low || b.high < a.low ? (Object) false : null;
                default -> compare("==", a, b) instanceof Boolean equal ? !equal : null;
            };
        }

        private Object sum() {
            Object left = product();
            while (peek().equals("+") || peek().equals("-")) left = arithmetic(code.get(at++), left, product());
            return left;
        }

        private Object product() {
            Object left = unary();
            while (peek().matches("[*/%]")) left = arithmetic(code.get(at++), left, unary());
            return left;
        }

        private static Object arithmetic(String kind, Object left, Object right) {
            if (!(left instanceof Number a && right instanceof Number b && a.single() && b.single())) return null;
            return switch (kind) {
                case "+" -> Number.of(a.low + b.low);
                case "-" -> Number.of(a.low - b.low);
                case "*" -> Number.of(a.low * b.low);
                // Only where the language says what comes out.
                case "%" -> a.low >= 0 && b.low > 0 ? Number.of(a.low % b.low) : null;
                default -> null;
            };
        }

        private Object unary() {
            if (accept("-")) return arithmetic("-", Number.of(0), unary());
            if (accept("+")) return unary();
            if (accept("!")) return unary() instanceof Boolean known ? !known : null;
            return part(primary());
        }

        /** Indices and parts of something that is not known. */
        private Object part(Object value) {
            while (true) {
                if (accept("[")) {
                    or();
                    expect("]");
                    value = null;
                } else if (accept(".")) {
                    at++;
                    value = null;
                } else return value;
            }
        }

        private Object primary() {
            if (accept("(")) {
                Object value = or();
                expect(")");
                return value;
            }
            String token = peek();
            at++;
            if (Character.isDigit(token.charAt(0)) || token.charAt(0) == '.') return Number.of(Double.parseDouble(token.replaceAll("[uUfF]$", "")));
            if (!Character.isJavaIdentifierStart(token.charAt(0))) throw new IllegalArgumentException("Unknown value " + token);
            if (accept("(")) return call(token);
            if (peek().equals(".") && values.containsKey(token + "." + code.get(at + 1))) {
                token += "." + code.get(at + 1);
                at += 2;
            }
            return values.get(token);
        }

        private Object call(String name) {
            int start = at;
            var arguments = new ArrayList<Object>();
            if (!accept(")")) {
                do arguments.add(or()); while (accept(","));
                expect(")");
            }
            String text = String.join("", code.subList(start, at - 1));
            // Terrain is always drawn in one of these stages, and a block outside of the grid is no concern.
            if (name.equals("any") && text.equals("equal(ivec3(renderStage),eligibleStages)") || name.equals("CheckInsideSceneVoxelVolume") && text.equals("voxelPos")) return true;
            if (arguments.size() != 1 || !(arguments.getFirst() instanceof Number value) || !value.single()) return null;
            return switch (name) {
                case "abs" -> Number.of(Math.abs(value.low));
                case "int" -> Number.of((long) value.low);
                case "uint" -> Number.of((long) value.low & 0xffffffffL);
                case "float" -> value;
                default -> null;
            };
        }
    }
}
