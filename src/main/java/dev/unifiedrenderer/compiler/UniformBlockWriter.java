package dev.unifiedrenderer.compiler;

import com.google.common.collect.MapMaker;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * CPU packing of the translator's bounded, 32-bit, column-major std140 subset.
 * No game semantics, descriptor binding, GPU upload or device-limit validation is provided.
 * Empty initialComponents means zero initialization, not a valid value for a required host input.
 * Values flatten array element, then matrix column, then vector row. Updates are transactional.
 * A block is checked once, by the first writer for it. Later writers only copy its defaults, so passes may make one per draw.
 */
public final class UniformBlockWriter {
    public record Limits(int maxBytes, int maxMembers, int maxArrayLength) {
        public static Limits defaults() { return new Limits(64 << 10, 2048, 4096); }
        public Limits {
            if (maxBytes < 16 || maxBytes > 16 << 20 || maxMembers < 1 || maxMembers > 65_536
                    || maxArrayLength < 1 || maxArrayLength > 1_048_576)
                throw new IllegalArgumentException("Uniform writer limits exceed the supported bounded range");
        }
    }

    public sealed interface Value permits FloatValue, IntValue, UIntValue, BoolValue { }
    public record FloatValue(float[] components) implements Value {
        public FloatValue { components = Objects.requireNonNull(components, "components").clone(); }
        @Override public float[] components() { return components.clone(); }
    }
    public record IntValue(int[] components) implements Value {
        public IntValue { components = Objects.requireNonNull(components, "components").clone(); }
        @Override public int[] components() { return components.clone(); }
    }
    /** Unsigned components are represented exactly by longs in the range 0..4294967295. */
    public record UIntValue(long[] components) implements Value {
        public UIntValue { components = Objects.requireNonNull(components, "components").clone(); }
        @Override public long[] components() { return components.clone(); }
    }
    public record BoolValue(boolean[] components) implements Value {
        public BoolValue { components = Objects.requireNonNull(components, "components").clone(); }
        @Override public boolean[] components() { return components.clone(); }
    }
    public static FloatValue floats(float... values) { return new FloatValue(values); }
    public static IntValue ints(int... values) { return new IntValue(values); }
    public static UIntValue uints(long... values) { return new UIntValue(values); }
    public static BoolValue bools(boolean... values) { return new BoolValue(values); }

    private enum Scalar { FLOAT, INT, UINT, BOOL }
    private record Member(LegacyShaderTranslator.UniformMember contract, Scalar scalar,
                          int rows, int columns, int elements, int components) {
        int at(int element, int column, int row) {
            return contract.offset() + element * contract.arrayStride() + column * contract.matrixStride() + row * 4;
        }
    }
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z_0-9]{0,255}");
    private static final Pattern TYPE_NAME = Pattern.compile("[iubd]?vec[234]|d?mat[234](?:x[234])?|[iu]?(?:sampler|image)(?:1D|2D|3D|Cube|2DRect|Buffer|1DArray|2DArray|CubeArray|2DMS|2DMSArray)(?:Shadow)?");
    private static final Pattern VECTOR = Pattern.compile("[iub]?vec[234]"), MATRIX = Pattern.compile("mat[234](?:x[234])?");
    private static final Pattern INTEGER = Pattern.compile("[+-]?(?:0|[1-9][0-9]*)");
    private static final Pattern UNSIGNED = Pattern.compile("[+]?(?:0|[1-9][0-9]*)[uU]?");
    private static final Pattern FLOAT = Pattern.compile("[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][+-]?[0-9]+)?[fF]?");
    private static final Set<String> KEYWORDS = Set.of(
            "attribute", "const", "uniform", "varying", "buffer", "shared", "coherent", "volatile", "restrict",
            "readonly", "writeonly", "atomic_uint", "layout", "centroid", "flat", "smooth", "noperspective",
            "patch", "sample", "invariant", "precise", "break", "continue", "do", "for", "while", "switch",
            "case", "default", "if", "else", "subroutine", "in", "out", "inout", "void", "true", "false",
            "discard", "return", "struct", "lowp", "mediump", "highp", "precision", "float", "double", "int", "uint", "bool");
    /** What a valid block looks like in memory. It must not refer to the block: that is the weak key it is found by. */
    private record Layout(Map<String, Member> members, byte[] defaults) { }
    /** By identity: comparing two blocks would read every member. */
    private static final Map<LegacyShaderTranslator.UniformBlock, Layout> LAYOUTS = new MapMaker().weakKeys().makeMap();
    private final LegacyShaderTranslator.UniformBlock contract;
    private final Map<String, Member> members;
    private final byte[] defaults, bytes;
    private final ByteBuffer output;

    public UniformBlockWriter(LegacyShaderTranslator.UniformBlock contract) {
        this(contract, LAYOUTS.computeIfAbsent(Objects.requireNonNull(contract, "contract"), block -> layout(block, Limits.defaults())));
    }

    public UniformBlockWriter(LegacyShaderTranslator.UniformBlock contract, Limits limits) {
        this(contract, layout(Objects.requireNonNull(contract, "contract"), Objects.requireNonNull(limits, "limits")));
    }

    private UniformBlockWriter(LegacyShaderTranslator.UniformBlock contract, Layout layout) {
        this.contract = contract;
        members = layout.members;
        defaults = layout.defaults;
        bytes = defaults.clone();
        output = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
    }

    private static Layout layout(LegacyShaderTranslator.UniformBlock contract, Limits limits) {
        requireName(contract.name(), "block");
        if (contract.descriptorSet() < 0 || contract.descriptorSet() > 31 || contract.binding() < 0 || contract.binding() > 65535)
            throw invalid("Invalid descriptor set or binding");
        if (contract.byteSize() < 0 || contract.byteSize() > limits.maxBytes() || contract.byteSize() % 16 != 0)
            throw invalid("Block byte size must be a multiple of 16 within the configured limit");
        if (contract.members().size() > limits.maxMembers()) throw invalid("Member count exceeds configured limit");
        if (contract.members().isEmpty() && contract.byteSize() != 0) throw invalid("An empty translator block must have zero byte size");

        var index = new LinkedHashMap<String, Member>();
        for (var member : contract.members()) {
            Objects.requireNonNull(member, "member");
            requireName(member.name(), "uniform");
            Member validated = validate(member, contract.byteSize(), limits);
            if (index.putIfAbsent(member.name(), validated) != null) throw invalid("Duplicate uniform name: " + member.name());
        }
        var ordered = new ArrayList<>(index.values());
        ordered.sort(Comparator.comparingInt(member -> member.contract.offset()));
        long previousEnd = 0;
        for (Member member : ordered) {
            if (member.contract.offset() < previousEnd) throw invalid("Overlapping uniform footprint: " + member.contract.name());
            previousEnd = (long) member.contract.offset() + member.contract.size();
        }
        var members = Map.copyOf(index);
        var defaults = new byte[contract.byteSize()];
        ByteBuffer initial = ByteBuffer.wrap(defaults).order(ByteOrder.nativeOrder());
        for (Member member : members.values()) {
            List<String> components = member.contract.initialComponents();
            String expression = member.contract.initialValue();
            if (components.isEmpty()) {
                if (expression != null) throw invalid("Initializer text lacks typed components: " + member.contract.name());
            } else {
                if (expression == null || expression.isBlank() || expression.length() > 4096)
                    throw invalid("Typed initializer lacks bounded source metadata: " + member.contract.name());
                if (member.contract.type().arrayLength() != 0) throw invalid("Translator array initializers are unsupported: " + member.contract.name());
                if (components.size() != member.components) throw invalid("Initializer component count mismatch: " + member.contract.name());
                int[] bits = new int[components.size()];
                for (int i = 0; i < bits.length; i++) bits[i] = initialBits(member, components.get(i));
                pack(initial, member, bits);
            }
        }
        return new Layout(members, defaults);
    }

    public LegacyShaderTranslator.UniformBlock contract() { return contract; }
    public int byteSize() { return contract.byteSize(); }

    /** An unfit value leaves the previous one untouched. */
    public synchronized void set(String name, Value value) {
        Member member = member(Objects.requireNonNull(name, "name"));
        check(member, Objects.requireNonNull(value, "value"));
        write(member, value);
    }

    /** All supplied uniforms commit together; any failure leaves the previous block untouched. */
    public synchronized void update(Map<String, ? extends Value> updates) {
        Objects.requireNonNull(updates, "updates");
        if (updates.size() > members.size()) throw invalid("Update count exceeds declared uniforms");
        for (var entry : updates.entrySet()) check(member(entry.getKey()), Objects.requireNonNull(entry.getValue(), "value"));
        for (var entry : updates.entrySet()) write(member(entry.getKey()), entry.getValue());
    }

    private Member member(String name) {
        Member member = members.get(name);
        if (member == null) throw invalid("Unknown uniform: " + name);
        return member;
    }

    private void write(Member member, Value value) {
        int component = 0;
        for (int element = 0; element < member.elements; element++)
            for (int column = 0; column < member.columns; column++)
                for (int row = 0; row < member.rows; row++) output.putInt(member.at(element, column, row), bits(value, component++));
    }

    /** Restores declared initializers and zero defaults, including padding. */
    public synchronized void reset() { System.arraycopy(defaults, 0, bytes, 0, bytes.length); }

    /** Detached read-only snapshot at position zero, in the current host's native byte order. */
    public synchronized ByteBuffer snapshot() {
        return ByteBuffer.wrap(bytes.clone()).asReadOnlyBuffer().order(ByteOrder.nativeOrder());
    }

    public synchronized byte[] copyBytes() { return bytes.clone(); }

    private static Member validate(LegacyShaderTranslator.UniformMember member, int blockBytes, Limits limits) {
        var type = Objects.requireNonNull(member.type(), "uniform type");
        String name = Objects.requireNonNull(type.glslType(), "GLSL type");
        if (name.length() > 16 || type.opaque()) throw invalid("Unsupported uniform type: " + member.name());
        Scalar scalar;
        int rows = 1, columns = 1;
        switch (name) {
            case "float" -> scalar = Scalar.FLOAT;
            case "int" -> scalar = Scalar.INT;
            case "uint" -> scalar = Scalar.UINT;
            case "bool" -> scalar = Scalar.BOOL;
            default -> {
                if (VECTOR.matcher(name).matches()) {
                    rows = name.charAt(name.length() - 1) - '0';
                    scalar = switch (name.charAt(0)) { case 'i' -> Scalar.INT; case 'u' -> Scalar.UINT; case 'b' -> Scalar.BOOL; default -> Scalar.FLOAT; };
                } else if (MATRIX.matcher(name).matches()) {
                    columns = name.charAt(3) - '0'; rows = name.length() == 4 ? columns : name.charAt(5) - '0'; scalar = Scalar.FLOAT;
                } else throw invalid("Unsupported GLSL uniform type: " + name);
            }
        }
        if (type.rows() != rows || type.columns() != columns || type.integral() != (scalar != Scalar.FLOAT))
            throw invalid("Inconsistent type metadata: " + member.name());
        if (type.arrayLength() < 0 || type.arrayLength() > limits.maxArrayLength()) throw invalid("Invalid uniform array length: " + member.name());
        int elements = Math.max(type.arrayLength(), 1);
        int alignment = columns > 1 || rows > 2 ? 16 : rows * 4;
        int elementSize = columns > 1 ? columns * 16 : rows * 4;
        int matrixStride = columns > 1 ? 16 : 0;
        int arrayStride = type.arrayLength() > 0 ? (elementSize + 15) / 16 * 16 : 0;
        if (arrayStride != 0) alignment = 16;
        long expectedSize = arrayStride == 0 ? elementSize : (long) arrayStride * elements;
        if (member.offset() < 0 || member.offset() % alignment != 0 || member.size() != expectedSize
                || member.arrayStride() != arrayStride || member.matrixStride() != matrixStride)
            throw invalid("Malformed std140 offset, size or stride: " + member.name());
        if ((long) member.offset() + expectedSize > blockBytes) throw invalid("Uniform extends beyond block bounds: " + member.name());
        if (member.declaredStages().isEmpty()) throw invalid("Uniform has no declaring stage: " + member.name());
        return new Member(member, scalar, rows, columns, elements, Math.multiplyExact(elements, rows * columns));
    }

    private static void check(Member member, Value value) {
        int count = switch (value) {
            case FloatValue item -> item.components.length;
            case IntValue item -> item.components.length;
            case UIntValue item -> item.components.length;
            case BoolValue item -> item.components.length;
        };
        if (count != member.components) throw invalid("Value component count mismatch for " + member.contract.name() + ": expected " + member.components + ", got " + count);
        switch (value) {
            case FloatValue item -> {
                requireScalar(member, Scalar.FLOAT);
                for (float component : item.components)
                    if (!Float.isFinite(component)) throw invalid("Nonfinite uniform value: " + member.contract.name());
            }
            case IntValue item -> requireScalar(member, Scalar.INT);
            case UIntValue item -> {
                requireScalar(member, Scalar.UINT);
                for (long component : item.components) unsignedBits(component);
            }
            case BoolValue item -> requireScalar(member, Scalar.BOOL);
        }
    }

    private static int bits(Value value, int component) {
        return switch (value) {
            case FloatValue item -> Float.floatToRawIntBits(item.components[component]);
            case IntValue item -> item.components[component];
            case UIntValue item -> (int) item.components[component];
            case BoolValue item -> item.components[component] ? 1 : 0;
        };
    }

    private static int initialBits(Member member, String value) {
        if (value == null || value.length() > 128) throw invalid("Invalid initializer component: " + member.contract.name());
        try {
            return switch (member.scalar) {
                case FLOAT -> {
                    if (!FLOAT.matcher(value).matches() || value.matches("[+-]?0[0-9]+")) throw invalid("Expected decimal float initializer: " + member.contract.name());
                    float parsed = Float.parseFloat(value);
                    if (!Float.isFinite(parsed)) throw invalid("Nonfinite initializer: " + member.contract.name());
                    yield Float.floatToRawIntBits(parsed);
                }
                case INT -> {
                    if (!INTEGER.matcher(value).matches()) throw invalid("Expected decimal int initializer: " + member.contract.name());
                    yield Integer.parseInt(value);
                }
                case UINT -> {
                    if (!UNSIGNED.matcher(value).matches()) throw invalid("Expected decimal uint initializer: " + member.contract.name());
                    yield unsignedBits(Long.parseLong(value.replaceFirst("[uU]$", "")));
                }
                case BOOL -> {
                    if (!value.equals("true") && !value.equals("false")) throw invalid("Expected boolean initializer: " + member.contract.name());
                    yield value.equals("true") ? 1 : 0;
                }
            };
        } catch (NumberFormatException invalid) {
            throw invalid("Initializer is out of range: " + member.contract.name());
        }
    }

    private static void pack(ByteBuffer output, Member member, int[] bits) {
        int component = 0;
        for (int element = 0; element < member.elements; element++)
            for (int column = 0; column < member.columns; column++)
                for (int row = 0; row < member.rows; row++) output.putInt(member.at(element, column, row), bits[component++]);
    }

    private static int unsignedBits(long value) {
        if (value < 0 || value > 0xffff_ffffL) throw invalid("Unsigned uniform value exceeds 32 bits");
        return (int) value;
    }
    private static void requireScalar(Member member, Scalar required) {
        if (member.scalar != required) throw invalid("Value scalar type mismatch for " + member.contract.name() + ": expected " + member.scalar + ", got " + required);
    }
    private static void requireName(String name, String kind) {
        if (name == null || !NAME.matcher(name).matches() || name.startsWith("gl_") || name.contains("__") || KEYWORDS.contains(name)
                || TYPE_NAME.matcher(name).matches())
            throw invalid("Invalid " + kind + " identifier: " + name);
    }
    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
