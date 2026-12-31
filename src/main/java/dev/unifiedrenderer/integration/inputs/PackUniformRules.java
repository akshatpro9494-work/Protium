package dev.unifiedrenderer.integration.inputs;

import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.integration.inputs.LegacyEnvironmentInputs.ClockFrame;
import dev.unifiedrenderer.integration.inputs.LegacyEnvironmentInputs.CustomSmoother;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The uniforms a pack works out itself, from the {@code uniform.*} and {@code variable.*} rules of its properties.
 * Compiled once per pack; {@link State} is what one pipeline remembers from frame to frame.
 *
 * <p>The language is the one Iris 1.11.7 evaluates: {@code * / %} bind tighter than {@code + -}, then comparisons, then
 * {@code &&} and {@code ||} on one level; a division is never whole; {@code if} evaluates only the branch it takes; and
 * every written {@code smooth} has its own memory. A rule that cannot be resolved is left out with a warning, as Iris does.
 * If the pack leaves it out itself for this version of the game, or it needs a constant of another version such as a biome, its
 * uniform keeps the value the shaders declare. For every other reason the uniform is missing where a program needs it.
 */
public final class PackUniformRules {
    private static final Pattern TOKEN = Pattern.compile(
            "\\s*([0-9]+(?:\\.[0-9]*)?|\\.[0-9]+|[A-Za-z_][A-Za-z_0-9]*|&&|\\|\\||[=!<>]=|[-+*/%<>!(),.])");
    private static final String[][] LEVELS = {{"&&", "||"}, {"==", "!=", "<", ">", "<=", ">="}, {"+", "-"}, {"*", "/", "%"}};
    private static final Pattern WRITTEN = Pattern.compile("(?m)^\\s*uniform\\.(bool|int|float|i?vec[234])\\.(\\w+)\\s*=");
    private static final String COMPONENTS = "xyzwrgbastpq";
    private static final Map<String, DoubleUnaryOperator> FUNCTIONS = Map.ofEntries(
            Map.entry("sin", Math::sin), Map.entry("cos", Math::cos), Map.entry("tan", Math::tan),
            Map.entry("asin", Math::asin), Map.entry("acos", Math::acos), Map.entry("atan", Math::atan),
            Map.entry("torad", Math::toRadians), Map.entry("radians", Math::toRadians),
            Map.entry("todeg", Math::toDegrees), Map.entry("degrees", Math::toDegrees),
            Map.entry("exp", Math::exp), Map.entry("exp2", x -> Math.pow(2, x)), Map.entry("exp10", x -> Math.pow(10, x)),
            Map.entry("log", Math::log), Map.entry("log2", x -> Math.log(x) / Math.log(2)), Map.entry("log10", Math::log10),
            Map.entry("sqrt", Math::sqrt), Map.entry("floor", Math::floor), Map.entry("ceil", Math::ceil),
            Map.entry("frac", x -> x - Math.floor(x)), Map.entry("sign", Math::signum), Map.entry("signum", Math::signum));

    private enum Kind { BOOL, WHOLE, REAL, VECTOR }
    private interface Whole { int at(State state); }
    private interface Real { float at(State state); }

    /** A typed expression. A truth value is a whole number of 0 or 1; a vector is its component expressions. */
    private record Node(Kind kind, Whole whole, Real real, List<Node> parts) {
        static Node truth(Whole value) { return new Node(Kind.BOOL, value, null, null); }
        static Node whole(Whole value) { return new Node(Kind.WHOLE, value, null, null); }
        static Node real(Real value) { return new Node(Kind.REAL, null, value, null); }
        static Node vector(List<Node> parts) { return new Node(Kind.VECTOR, null, null, List.copyOf(parts)); }

        Real number() {
            return switch (kind) {
                case REAL -> real;
                case WHOLE -> { var value = whole; yield state -> value.at(state); }
                default -> throw new IllegalArgumentException("a number was expected");
            };
        }
        Whole condition() {
            if (kind != Kind.BOOL) throw new IllegalArgumentException("a condition was expected");
            return whole;
        }
    }

    /** The rule is not for this version of the game. */
    private static final class OtherVersion extends IllegalArgumentException {
        OtherVersion(String message) { super(message); }
    }

    private record Rule(String name, String type, boolean exposed, String source) { }
    private record Input(String name, String type, int slot) { }
    /** One evaluated component; the slot is where later rules read it. */
    private record Step(Whole whole, Real real, int slot) { }
    private record Output(String name, String type, int slot) { }

    private final Map<String, String> inputTypes;
    private final Map<String, Rule> rules = new LinkedHashMap<>();
    private final Map<String, Node> resolved = new HashMap<>();
    private final Set<String> failed = new HashSet<>();
    /** The type of every uniform rule in the file, whether or not its conditions hold here. */
    private final Map<String, String> written = new LinkedHashMap<>();
    private final Set<String> otherVersion = new HashSet<>();
    private final Map<Integer, float[]> declared = new HashMap<>();
    private final Set<String> resolving = new HashSet<>();
    private final List<Input> inputs = new ArrayList<>();
    private final List<Step> steps = new ArrayList<>();
    private final List<Output> outputs = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private int slots;
    private int smoothers;

    private PackUniformRules(Map<String, String> inputTypes) { this.inputTypes = Map.copyOf(inputTypes); }

    /**
     * @param properties the pack's processed shaders.properties
     * @param inputTypes the GLSL type of every value the game supplies, by uniform name
     */
    public static PackUniformRules compile(Map<String, String> properties, Map<String, String> inputTypes) {
        return compile(properties, inputTypes, "", name -> null);
    }

    /**
     * @param text the pack's shaders.properties as it is written
     * @param start the value the pack's shaders declare for a uniform, or null
     */
    public static PackUniformRules compile(Map<String, String> properties, Map<String, String> inputTypes, String text, Function<String, float[]> start) {
        var compiled = new PackUniformRules(inputTypes);
        for (var match = WRITTEN.matcher(text); match.find(); ) if (!inputTypes.containsKey(match.group(2))) compiled.written.putIfAbsent(match.group(2), match.group(1));
        properties.forEach((key, source) -> {
            var parts = key.split("\\.");
            if (parts.length != 3 || !parts[0].equals("uniform") && !parts[0].equals("variable")) return;
            if (inputTypes.containsKey(parts[2])) compiled.warnings.add(key + ": the game already supplies this value");
            else if (compiled.rules.putIfAbsent(parts[2], new Rule(parts[2], parts[1], parts[0].equals("uniform"), source)) != null)
                compiled.warnings.add(key + ": the name is already taken by another rule");
        });
        for (String name : compiled.rules.keySet()) if (!compiled.failed.contains(name)) compiled.resolve(name);
        compiled.written.keySet().removeAll(compiled.rules.keySet());
        for (var rule : compiled.rules.values()) if (rule.exposed && compiled.otherVersion.contains(rule.name)) compiled.written.put(rule.name, rule.type);
        compiled.written.forEach((name, type) -> {
            // No step ever writes this slot.
            compiled.outputs.add(new Output(name, type, compiled.slots));
            var value = start.apply(name);
            if (value != null && value.length == size(type)) compiled.declared.put(compiled.slots, value);
            compiled.slots += size(type);
        });
        return compiled;
    }

    public List<String> warnings() { return List.copyOf(warnings); }
    public State newState() { return new State(); }

    /** The rules that reach the shaders, with their GLSL types. */
    public Map<String, String> types() {
        var types = new TreeMap<String, String>();
        for (var output : outputs) types.put(output.name, output.type);
        return types;
    }

    /** What one pipeline remembers: the last value of every {@code smooth}. */
    public final class State {
        private final int[] whole = new int[slots];
        private final float[] real = new float[slots];
        private final CustomSmoother[] smoothing = new CustomSmoother[smoothers];
        private ClockFrame frame;

        private State() {
            for (int i = 0; i < smoothing.length; i++) smoothing[i] = new CustomSmoother();
            declared.forEach((slot, value) -> {
                for (int i = 0; i < value.length; i++) {
                    real[slot + i] = value[i];
                    whole[slot + i] = (int) value[i];
                }
            });
        }

        /** Evaluates every rule once, in dependency order. Call exactly once per rendered world frame. */
        public Map<String, UniformBlockWriter.Value> update(ClockFrame clock, Map<String, UniformBlockWriter.Value> game) {
            frame = clock;
            for (var input : inputs) {
                var value = game.get(input.name);
                switch (value) {
                    case UniformBlockWriter.FloatValue floats -> store(input, floats.components());
                    case UniformBlockWriter.IntValue ints -> { var all = ints.components(); for (int i = 0; i < all.length; i++) whole[input.slot + i] = all[i]; }
                    case UniformBlockWriter.BoolValue bools -> whole[input.slot] = bools.components()[0] ? 1 : 0;
                    case null, default -> throw new IllegalStateException("The game did not supply " + input.name + " for the pack's uniform rules");
                }
            }
            for (var step : steps) {
                if (step.whole != null) whole[step.slot] = step.whole.at(this);
                else real[step.slot] = step.real.at(this);
            }
            var values = new HashMap<String, UniformBlockWriter.Value>(outputs.size() * 2);
            for (var output : outputs) values.put(output.name, switch (output.type) {
                case "bool" -> UniformBlockWriter.bools(whole[output.slot] != 0);
                case "int" -> UniformBlockWriter.ints(whole[output.slot]);
                default -> UniformBlockWriter.floats(java.util.Arrays.copyOfRange(real, output.slot, output.slot + size(output.type)));
            });
            return values;
        }
        private void store(Input input, float[] all) { System.arraycopy(all, 0, real, input.slot, all.length); }
    }

    private Node resolve(String name) {
        var known = resolved.get(name);
        if (known != null) return known;
        String input = inputTypes.get(name);
        if (input != null) return input(name, input);
        var rule = rules.get(name);
        if (rule == null) throw written.containsKey(name) || name.matches("[A-Z][A-Z0-9_]*") ? new OtherVersion("not in this version: " + name)
                : new IllegalArgumentException("unknown value " + name);
        if (failed.contains(name)) throw noValue(name);
        if (!resolving.add(name)) throw new IllegalArgumentException(name + " depends on itself");
        try {
            var value = define(rule);
            resolved.put(name, value);
            return value;
        } catch (IllegalArgumentException failure) {
            failed.add(name);
            warnings.add((rule.exposed ? "uniform " : "variable ") + name + ": " + failure.getMessage());
            // Only a rule that needs this one fails with it; the rules in the list are tried one by one.
            if (failure instanceof OtherVersion) otherVersion.add(name);
            if (resolving.size() > 1) throw noValue(name);
            return null;
        } finally {
            resolving.remove(name);
        }
    }

    private IllegalArgumentException noValue(String name) {
        String message = name + " has no value";
        return otherVersion.contains(name) ? new OtherVersion(message) : new IllegalArgumentException(message);
    }

    private Node input(String name, String type) {
        int slot = slots;
        slots += size(type);
        inputs.add(new Input(name, type, slot));
        var node = read(type, slot);
        resolved.put(name, node);
        return node;
    }

    private Node define(Rule rule) {
        int width = size(rule.type);
        var parser = new Parser(rule.source);
        var value = parser.expression(0);
        parser.end();
        var parts = value.kind == Kind.VECTOR ? value.parts : List.of(value);
        if (parts.size() != width) throw new IllegalArgumentException("the value does not fit " + rule.type);
        int slot = slots;
        slots += width;
        for (int i = 0; i < width; i++) {
            var part = parts.get(i);
            steps.add(switch (rule.type) {
                case "bool" -> new Step(part.condition(), null, slot);
                case "int" -> {
                    if (part.kind == Kind.WHOLE) yield new Step(part.whole, null, slot);
                    var number = part.number();
                    yield new Step(state -> (int) number.at(state), null, slot);
                }
                default -> new Step(null, part.number(), slot + i);
            });
        }
        if (rule.exposed) outputs.add(new Output(rule.name, rule.type, slot));
        return read(rule.type, slot);
    }

    private static int size(String type) {
        return switch (type) {
            case "bool", "int", "float" -> 1;
            case "vec2", "ivec2" -> 2;
            case "vec3", "ivec3" -> 3;
            case "vec4", "ivec4" -> 4;
            default -> throw new IllegalArgumentException("values of type " + type + " are not usable in a rule");
        };
    }

    private static Node read(String type, int slot) {
        if (type.equals("bool")) return Node.truth(state -> state.whole[slot]);
        if (type.equals("int")) return Node.whole(state -> state.whole[slot]);
        if (type.equals("float")) return Node.real(state -> state.real[slot]);
        var parts = new ArrayList<Node>();
        for (int i = 0; i < size(type); i++) parts.add(read(type.startsWith("i") ? "int" : "float", slot + i));
        return Node.vector(parts);
    }

    private final class Parser {
        private final List<String> tokens = new ArrayList<>();
        private int next;

        Parser(String source) {
            var matcher = TOKEN.matcher(source);
            int end = 0;
            while (end < source.length() && matcher.find(end) && matcher.start() == end) {
                tokens.add(matcher.group(1));
                end = matcher.end();
            }
            if (!source.substring(end).isBlank()) throw new IllegalArgumentException("unreadable text " + source.substring(end).strip());
        }

        void end() { if (next < tokens.size()) throw new IllegalArgumentException("unexpected " + tokens.get(next)); }
        private String peek() { return next < tokens.size() ? tokens.get(next) : ""; }
        private boolean take(String token) {
            if (!peek().equals(token)) return false;
            next++;
            return true;
        }
        private void need(String token) { if (!take(token)) throw new IllegalArgumentException("expected " + token + " before " + peek()); }

        Node expression(int level) {
            if (level == LEVELS.length) return unary();
            var left = expression(level + 1);
            while (List.of(LEVELS[level]).contains(peek())) {
                String operator = tokens.get(next++);
                left = binary(operator, left, expression(level + 1));
            }
            return left;
        }

        private Node unary() {
            if (take("!")) { var value = unary().condition(); return Node.truth(state -> 1 - value.at(state)); }
            if (take("-")) {
                var value = unary();
                if (value.kind == Kind.WHOLE) { var whole = value.whole; return Node.whole(state -> -whole.at(state)); }
                var number = value.number();
                return Node.real(state -> -number.at(state));
            }
            var value = primary();
            while (take(".")) {
                int component = peek().length() == 1 ? COMPONENTS.indexOf(peek()) % 4 : -1;
                if (component < 0 || value.kind != Kind.VECTOR || component >= value.parts.size())
                    throw new IllegalArgumentException("no component " + peek());
                next++;
                value = value.parts.get(component);
            }
            return value;
        }

        private Node primary() {
            String token = peek();
            next++;
            if (token.equals("(")) { var value = expression(0); need(")"); return value; }
            if (token.isEmpty()) throw new IllegalArgumentException("the expression ends early");
            if (number(token)) {
                if (token.indexOf('.') >= 0) { float value = Float.parseFloat(token); return Node.real(state -> value); }
                int value = Integer.parseInt(token);
                return Node.whole(state -> value);
            }
            if (!Character.isLetter(token.charAt(0)) && token.charAt(0) != '_') throw new IllegalArgumentException("unexpected " + token);
            if (take("(")) return call(token);
            return switch (token) {
                case "true" -> Node.truth(state -> 1);
                case "false" -> Node.truth(state -> 0);
                case "pi" -> Node.real(state -> (float) Math.PI);
                default -> resolve(token);
            };
        }

        private static boolean number(String token) { return Character.isDigit(token.charAt(0)) || token.length() > 1 && token.charAt(0) == '.'; }

        private Node call(String name) {
            boolean literalFirst = number(peek().isEmpty() ? " " : peek()) && next + 1 < tokens.size() && tokens.get(next + 1).equals(",");
            var arguments = new ArrayList<Node>();
            if (!take(")")) {
                do arguments.add(expression(0)); while (take(","));
                need(")");
            }
            return function(name, arguments, literalFirst);
        }
    }

    private Node function(String name, List<Node> arguments, boolean literalFirst) {
        int count = arguments.size();
        var simple = FUNCTIONS.get(name);
        if (simple != null && count == 1) {
            var value = arguments.getFirst().number();
            return Node.real(state -> (float) simple.applyAsDouble(value.at(state)));
        }
        return switch (name + (count > 3 ? "+" : count)) {
            case "abs1" -> {
                var value = arguments.getFirst();
                if (value.kind == Kind.WHOLE) yield Node.whole(state -> Math.abs(value.whole.at(state)));
                var number = value.number();
                yield Node.real(state -> Math.abs(number.at(state)));
            }
            case "pow2" -> twice(arguments, Math::pow);
            case "atan2", "atan22" -> twice(arguments, Math::atan2);
            case "log2" -> twice(arguments, (base, x) -> Math.log(x) / Math.log(base));
            case "random0" -> Node.real(state -> java.util.concurrent.ThreadLocalRandom.current().nextFloat());
            case "not1" -> { var value = arguments.getFirst().condition(); yield Node.truth(state -> 1 - value.at(state)); }
            case "min2", "min3", "min+", "max2", "max3", "max+" -> {
                var result = arguments.getFirst();
                for (int i = 1; i < count; i++) result = extreme(name.equals("min"), result, arguments.get(i));
                yield result;
            }
            case "clamp3" -> extreme(false, arguments.get(1), extreme(true, arguments.get(2), arguments.getFirst()));
            case "mix3" -> {
                Real a = arguments.get(0).number(), b = arguments.get(1).number(), blend = arguments.get(2).number();
                yield Node.real(state -> { float from = a.at(state); return from + (b.at(state) - from) * blend.at(state); });
            }
            case "edge2" -> {
                Real limit = arguments.get(0).number(), value = arguments.get(1).number();
                yield Node.real(state -> { float at = limit.at(state); return value.at(state) < at ? 0 : 1; });
            }
            case "fmod2" -> {
                Node a = arguments.get(0), b = arguments.get(1);
                if (a.kind == Kind.WHOLE && b.kind == Kind.WHOLE) yield Node.whole(state -> Math.floorMod(a.whole.at(state), b.whole.at(state)));
                Real value = a.number(), divisor = b.number();
                yield Node.real(state -> { float x = value.at(state), y = divisor.at(state); return (x % y + y) % y; });
            }
            case "between3" -> {
                Real value = arguments.get(0).number(), low = arguments.get(1).number(), high = arguments.get(2).number();
                yield Node.truth(state -> { float x = value.at(state); return x >= low.at(state) & x <= high.at(state) ? 1 : 0; });
            }
            case "equals2" -> binary("==", arguments.get(0), arguments.get(1));
            case "equals3" -> {
                Real a = arguments.get(0).number(), b = arguments.get(1).number(), margin = arguments.get(2).number();
                yield Node.truth(state -> Math.abs(a.at(state) - b.at(state)) <= margin.at(state) ? 1 : 0);
            }
            case "in2", "in3", "in+" -> {
                var value = arguments.getFirst().number();
                var choices = arguments.subList(1, count).stream().map(Node::number).toArray(Real[]::new);
                yield Node.truth(state -> {
                    float x = value.at(state);
                    for (var choice : choices) if (choice.at(state) == x) return 1;
                    return 0;
                });
            }
            case "vec22", "vec33", "vec4+" -> Node.vector(arguments.stream().map(part -> Node.real(part.number())).toList());
            case "if3", "if+" -> branch(arguments, 0);
            case "smooth1", "smooth2", "smooth3", "smooth+" -> smooth(arguments, literalFirst && count > 1 ? 1 : 0);
            default -> throw new IllegalArgumentException("unknown function " + name + " with " + count + " arguments");
        };
    }

    private static Node twice(List<Node> arguments, DoubleBinaryOperator operator) {
        Real a = arguments.get(0).number(), b = arguments.get(1).number();
        return Node.real(state -> (float) operator.applyAsDouble(a.at(state), b.at(state)));
    }

    private static Node extreme(boolean least, Node a, Node b) {
        if (a.kind == Kind.WHOLE && b.kind == Kind.WHOLE)
            return Node.whole(least ? state -> Math.min(a.whole.at(state), b.whole.at(state)) : state -> Math.max(a.whole.at(state), b.whole.at(state)));
        Real x = a.number(), y = b.number();
        return Node.real(least ? state -> Math.min(x.at(state), y.at(state)) : state -> Math.max(x.at(state), y.at(state)));
    }

    /** {@code if(condition, value, condition, value, ..., otherwise)}. */
    private static Node branch(List<Node> arguments, int from) {
        if (from == arguments.size() - 1) return arguments.get(from);
        if (from + 2 >= arguments.size()) throw new IllegalArgumentException("if needs a value for the remaining case");
        var condition = arguments.get(from).condition();
        Node yes = arguments.get(from + 1), no = branch(arguments, from + 2);
        if (yes.kind == no.kind && (yes.kind == Kind.WHOLE || yes.kind == Kind.BOOL))
            return new Node(yes.kind, state -> condition.at(state) != 0 ? yes.whole.at(state) : no.whole.at(state), null, null);
        Real first = yes.number(), second = no.number();
        return Node.real(state -> condition.at(state) != 0 ? first.at(state) : second.at(state));
    }

    /** {@code smooth([number,] value [, fade | , up, down])}. The leading number only names the smoother and has no effect. */
    private Node smooth(List<Node> arguments, int from) {
        int count = arguments.size() - from;
        if (count > 3) throw new IllegalArgumentException("smooth takes at most a value and two times");
        int index = smoothers++;
        var value = arguments.get(from).number();
        Real up = count > 1 ? arguments.get(from + 1).number() : state -> 1;
        Real down = count > 2 ? arguments.get(from + 2).number() : null;
        return Node.real(state -> {
            float target = value.at(state), rise = up.at(state);
            return state.smoothing[index].update(state.frame, target, rise, down == null ? rise : down.at(state));
        });
    }

    private static Node binary(String operator, Node a, Node b) {
        if (operator.equals("&&") || operator.equals("||")) {
            Whole x = a.condition(), y = b.condition();
            return Node.truth(operator.equals("&&") ? state -> x.at(state) & y.at(state) : state -> x.at(state) | y.at(state));
        }
        if (a.kind == b.kind && (a.kind == Kind.WHOLE || a.kind == Kind.BOOL)) {
            Whole x = a.whole, y = b.whole;
            switch (operator) {
                case "==": return Node.truth(state -> x.at(state) == y.at(state) ? 1 : 0);
                case "!=": return Node.truth(state -> x.at(state) != y.at(state) ? 1 : 0);
                default: if (a.kind == Kind.BOOL) throw new IllegalArgumentException(operator + " needs numbers");
            }
            switch (operator) {
                case "+": return Node.whole(state -> x.at(state) + y.at(state));
                case "-": return Node.whole(state -> x.at(state) - y.at(state));
                case "*": return Node.whole(state -> x.at(state) * y.at(state));
                case "%": return Node.whole(state -> x.at(state) % y.at(state));
                case "<": return Node.truth(state -> x.at(state) < y.at(state) ? 1 : 0);
                case ">": return Node.truth(state -> x.at(state) > y.at(state) ? 1 : 0);
                case "<=": return Node.truth(state -> x.at(state) <= y.at(state) ? 1 : 0);
                case ">=": return Node.truth(state -> x.at(state) >= y.at(state) ? 1 : 0);
                default: // A division is never whole.
            }
        }
        Real x = a.number(), y = b.number();
        return switch (operator) {
            case "+" -> Node.real(state -> x.at(state) + y.at(state));
            case "-" -> Node.real(state -> x.at(state) - y.at(state));
            case "*" -> Node.real(state -> x.at(state) * y.at(state));
            case "/" -> Node.real(state -> x.at(state) / y.at(state));
            case "%" -> Node.real(state -> x.at(state) % y.at(state));
            case "==" -> Node.truth(state -> x.at(state) == y.at(state) ? 1 : 0);
            case "!=" -> Node.truth(state -> x.at(state) != y.at(state) ? 1 : 0);
            case "<" -> Node.truth(state -> x.at(state) < y.at(state) ? 1 : 0);
            case ">" -> Node.truth(state -> x.at(state) > y.at(state) ? 1 : 0);
            case "<=" -> Node.truth(state -> x.at(state) <= y.at(state) ? 1 : 0);
            case ">=" -> Node.truth(state -> x.at(state) >= y.at(state) ? 1 : 0);
            default -> throw new IllegalArgumentException("unknown operator " + operator);
        };
    }
}
