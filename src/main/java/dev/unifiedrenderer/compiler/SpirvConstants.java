package dev.unifiedrenderer.compiler;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.util.spvc.Spv.*;

/**
 * Builds uniforms into a compiled shader: every read of a chosen member of the uniform block becomes a constant.
 *
 * <p>The result calculates the same, but the driver may order its steps differently, so single pixels can differ by single
 * steps of brightness. That happens with any constant, even with zeros and ones alone.
 *
 * <p>Reads through computed indices and members that are arrays stay as they are. The block, its layout and all other
 * reads do not change, so the result fits the descriptor sets of the original.
 */
public final class SpirvConstants {
    private static final int HEADER = 5, COLUMN_BYTES = 16;

    private final int[] code;
    private final ByteBuffer block;
    /** The declaration of each type, as the position of its instruction. */
    private final Map<Integer, Integer> types = new HashMap<>();
    private final Map<Integer, Integer> integers = new HashMap<>();
    private final Map<Place, Integer> constants = new HashMap<>();
    private final Words added = new Words(256);
    private int bound;

    private static final class Words {
        int[] data;
        int count;
        Words(int size) { data = new int[size]; }
        void add(int... words) { add(words, 0, words.length); }
        void add(int[] from, int start, int length) {
            if (count + length > data.length) data = Arrays.copyOf(data, Math.max(data.length * 2, count + length));
            System.arraycopy(from, start, data, count, length);
            count += length;
        }
    }

    /** A place in the block and the type that is read there. */
    private record Place(int type, int offset) {}

    private SpirvConstants(int[] code, ByteBuffer block) {
        this.code = code;
        this.block = block;
        bound = code[3];
    }

    /**
     * @param spirv   a module of this mod's compiler, with the names of its block members
     * @param uniform the contents of the block, as the shader would read them
     * @param members the names of the members to build in; unknown names are ignored
     */
    public static byte[] fold(byte[] spirv, byte[] uniform, Set<String> members) {
        if (spirv.length < HEADER * 4 || (spirv.length & 3) != 0) throw new IllegalArgumentException("Not a SPIR-V module");
        var code = new int[spirv.length / 4];
        ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().get(code);
        if (code[0] != SpvMagicNumber) throw new IllegalArgumentException("Not a SPIR-V module");
        return new SpirvConstants(code, ByteBuffer.wrap(uniform).order(ByteOrder.LITTLE_ENDIAN)).fold(members);
    }

    private byte[] fold(Set<String> members) {
        // Struct and member number of every chosen member, and where it starts in the block.
        var chosen = new HashMap<Long, Integer>();
        var variables = new HashMap<Integer, Integer>();
        var pointers = new HashMap<Integer, Place>();
        var out = new Words(code.length + 1024);
        out.add(code, 0, HEADER);
        int functions = -1;
        for (int at = HEADER, words; at < code.length; at += words) {
            words = code[at] >>> 16;
            if (words == 0 || at + words > code.length) throw new IllegalArgumentException("Broken SPIR-V instruction");
            switch (code[at] & 0xffff) {
                case SpvOpMemberName -> { if (members.contains(string(at + 3, at + words))) chosen.put(key(code[at + 1], code[at + 2]), -1); }
                case SpvOpMemberDecorate -> {
                    if (code[at + 3] == SpvDecorationOffset) chosen.computeIfPresent(key(code[at + 1], code[at + 2]), positioned(code[at + 4]));
                }
                case SpvOpTypeFloat, SpvOpTypeInt, SpvOpTypeVector, SpvOpTypeMatrix, SpvOpTypeStruct, SpvOpTypePointer -> types.put(code[at + 1], at);
                case SpvOpConstant -> { if (words == 4) integers.put(code[at + 2], code[at + 3]); }
                case SpvOpVariable -> { if (code[at + 3] == SpvStorageClassUniform) variables.put(code[at + 2], code[types.get(code[at + 1]) + 3]); }
                case SpvOpFunction -> { if (functions < 0) functions = out.count; }
                case SpvOpAccessChain, SpvOpInBoundsAccessChain -> {
                    var struct = variables.get(code[at + 3]);
                    if (struct != null) {
                        var place = resolve(struct, chosen, at, words);
                        if (place != null) pointers.put(code[at + 2], place);
                    }
                }
                case SpvOpLoad -> {
                    var place = pointers.get(code[at + 3]);
                    int constant = place == null ? 0 : constant(place);
                    if (constant != 0) {
                        out.add(4 << 16 | SpvOpCopyObject, code[at + 1], code[at + 2], constant);
                        continue;
                    }
                }
                default -> { }
            }
            out.add(code, at, words);
        }
        out.data[3] = bound;
        if (functions < 0) functions = out.count;
        var result = ByteBuffer.allocate((out.count + added.count) * 4).order(ByteOrder.LITTLE_ENDIAN);
        result.asIntBuffer().put(out.data, 0, functions).put(added.data, 0, added.count).put(out.data, functions, out.count - functions);
        return result.array();
    }

    private static java.util.function.BiFunction<Long, Integer, Integer> positioned(int offset) { return (key, unknown) -> offset; }

    private static long key(int first, int second) { return (long) first << 32 | second & 0xffffffffL; }

    /** @return what the access at {@code at} points at, or null when it must stay a read */
    private Place resolve(int struct, Map<Long, Integer> chosen, int at, int words) {
        if (words < 5) return null;
        var member = integers.get(code[at + 4]);
        var start = member == null ? null : chosen.get(key(struct, member));
        if (start == null || start < 0) return null;
        int offset = start, type = code[types.get(struct) + 2 + member];
        for (int i = at + 5; i < at + words; i++) {
            var index = integers.get(code[i]);
            int parts = parts(type);
            if (index == null || parts == 0) return null;
            offset += index * step(type);
            type = code[types.get(type) + 2];
        }
        return new Place(type, offset);
    }

    private int kind(int type) {
        var declaration = types.get(type);
        return declaration == null ? 0 : code[declaration] & 0xffff;
    }

    /** The components of a vector or the columns of a matrix, otherwise 0. */
    private int parts(int type) {
        int kind = kind(type);
        return kind == SpvOpTypeVector || kind == SpvOpTypeMatrix ? code[types.get(type) + 3] : 0;
    }

    private int step(int type) { return kind(type) == SpvOpTypeVector ? 4 : COLUMN_BYTES; }

    /** The constant for what lies at {@code place}, or 0 when it can have none. */
    private int constant(Place place) {
        var known = constants.get(place);
        if (known != null) return known;
        int kind = kind(place.type()), parts = parts(place.type()), id = 0;
        if (kind == SpvOpTypeFloat || kind == SpvOpTypeInt) {
            if (code[types.get(place.type()) + 2] == 32 && place.offset() + 4 <= block.capacity())
                added.add(4 << 16 | SpvOpConstant, place.type(), id = bound++, block.getInt(place.offset()));
        } else if (parts != 0) {
            var words = new int[parts + 3];
            boolean all = true;
            for (int i = 0; i < parts; i++)
                all &= (words[i + 3] = constant(new Place(code[types.get(place.type()) + 2], place.offset() + i * step(place.type())))) != 0;
            if (all) {
                words[0] = words.length << 16 | SpvOpConstantComposite;
                words[1] = place.type();
                words[2] = id = bound++;
                added.add(words);
            }
        }
        constants.put(place, id);
        return id;
    }

    private String string(int from, int to) {
        var bytes = ByteBuffer.allocate((to - from) * 4).order(ByteOrder.LITTLE_ENDIAN);
        bytes.asIntBuffer().put(code, from, to - from);
        int length = 0;
        while (length < bytes.capacity() && bytes.get(length) != 0) length++;
        return new String(bytes.array(), 0, length, StandardCharsets.UTF_8);
    }
}
