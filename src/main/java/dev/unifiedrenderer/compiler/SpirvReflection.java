package dev.unifiedrenderer.compiler;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.spvc.SpvcEntryPoint;
import org.lwjgl.util.spvc.SpvcReflectedResource;
import static org.lwjgl.util.spvc.Spvc.*;
import static org.lwjgl.util.spvc.Spv.*;

/** Reflection of compiler-produced SPIR-V using Minecraft's bundled SPIRV-Cross.
 * This is neither spirv-val nor a sandbox for arbitrary untrusted native compiler input.
 * All returned data is owned by Java; no native handles escape the operation.
 */
public final class SpirvReflection {
    public enum Kind {
        UNIFORM_BUFFER(SPVC_RESOURCE_TYPE_UNIFORM_BUFFER), STORAGE_BUFFER(SPVC_RESOURCE_TYPE_STORAGE_BUFFER),
        INPUT(SPVC_RESOURCE_TYPE_STAGE_INPUT), OUTPUT(SPVC_RESOURCE_TYPE_STAGE_OUTPUT),
        SUBPASS_INPUT(SPVC_RESOURCE_TYPE_SUBPASS_INPUT), STORAGE_IMAGE(SPVC_RESOURCE_TYPE_STORAGE_IMAGE),
        SAMPLED_IMAGE(SPVC_RESOURCE_TYPE_SAMPLED_IMAGE), ATOMIC_COUNTER(SPVC_RESOURCE_TYPE_ATOMIC_COUNTER),
        PUSH_CONSTANT(SPVC_RESOURCE_TYPE_PUSH_CONSTANT), SEPARATE_IMAGE(SPVC_RESOURCE_TYPE_SEPARATE_IMAGE),
        SEPARATE_SAMPLER(SPVC_RESOURCE_TYPE_SEPARATE_SAMPLERS),
        ACCELERATION_STRUCTURE(SPVC_RESOURCE_TYPE_ACCELERATION_STRUCTURE);
        private final int value;
        Kind(int value) { this.value = value; }
    }
    /** A non-literal dimension holds a specialization-constant ID, not a resolved array length. */
    public record ArrayDimension(boolean literal, long value) { }
    public record Member(String name, Type type, Integer offset, Integer arrayStride,
                         Integer matrixStride, boolean rowMajor) { }
    /** baseType uses SPVC_BASETYPE_* values; array dimensions retain SPIRV-Cross ordering. */
    public record Type(int baseType, int bitWidth, int vectorSize, int columns,
                       List<ArrayDimension> arrayDimensions, List<Member> members) {
        public Type { arrayDimensions = List.copyOf(arrayDimensions); members = List.copyOf(members); }
    }
    public record Resource(Kind kind, int id, String name, Integer descriptorSet, Integer binding,
                           Integer location, Type type, Long declaredStructSize) { }
    public record EntryPoint(String name, int executionModel) { }
    public record Module(List<EntryPoint> entryPoints, List<Resource> resources) {
        public Module { entryPoints = List.copyOf(entryPoints); resources = List.copyOf(resources); }
    }
    private static final int MAX_BYTES = 64 << 20, MAX_IDS = 1_000_000, MAX_ITEMS = 16_384;
    private SpirvReflection() { }

    public static Module inspect(byte[] spirv) {
        Objects.requireNonNull(spirv, "spirv");
        checkFraming(spirv);
        long context = 0;
        ByteBuffer code = null;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var out = stack.mallocPointer(1);
            int status = spvc_context_create(out);
            if (status != SPVC_SUCCESS) throw new IllegalStateException("SPIRV-Cross context allocation failed: " + status);
            context = out.get(0);
            code = MemoryUtil.memAlloc(spirv.length).order(ByteOrder.LITTLE_ENDIAN).put(spirv).flip();
            check(context, spvc_context_parse_spirv(context, code.asIntBuffer(), spirv.length / 4, out), "parse SPIR-V");
            check(context, spvc_context_create_compiler(context, SPVC_BACKEND_NONE, out.get(0),
                    SPVC_CAPTURE_MODE_TAKE_OWNERSHIP, out), "create reflection compiler");
            long compiler = out.get(0);
            var count = stack.mallocPointer(1);
            check(context, spvc_compiler_get_entry_points(compiler, out, count), "read entry points");
            int entryCount = boundedCount(count.get(0), "entry points");
            var entries = new ArrayList<EntryPoint>();
            var nativeEntries = SpvcEntryPoint.create(out.get(0), entryCount);
            for (int i = 0; i < entryCount; i++) {
                var entry = nativeEntries.get(i);
                entries.add(new EntryPoint(entry.nameString(), entry.execution_model()));
            }
            // Reflection resources are entry-point dependent. Avoid silently describing only one of several.
            if (entryCount != 1) throw new IllegalArgumentException("Reflection requires exactly one entry point; found " + entryCount);
            check(context, spvc_compiler_create_shader_resources(compiler, out), "enumerate shader resources");
            long resources = out.get(0);
            var result = new ArrayList<Resource>();
            int[] budget = {MAX_ITEMS};
            for (Kind kind : Kind.values()) {
                check(context, spvc_resources_get_resource_list_for_type(resources, kind.value, out, count), "read " + kind);
                int resourceCount = boundedCount(count.get(0), "resources");
                var nativeResources = SpvcReflectedResource.create(out.get(0), resourceCount);
                for (int i = 0; i < resourceCount; i++) {
                    var resource = nativeResources.get(i);
                    int id = resource.id();
                    Type type = readType(context, compiler, resource.type_id(), 0, budget);
                    Long declaredSize = null;
                    if (kind == Kind.UNIFORM_BUFFER || kind == Kind.STORAGE_BUFFER || kind == Kind.PUSH_CONSTANT) {
                        long baseType = spvc_compiler_get_type_handle(compiler, resource.base_type_id());
                        check(context, spvc_compiler_get_declared_struct_size(compiler, baseType, count), "read block extent");
                        declaredSize = count.get(0); // Runtime arrays have zero length here; not an allocation recommendation.
                    }
                    result.add(new Resource(kind, id, resource.nameString(),
                            decoration(compiler, id, SpvDecorationDescriptorSet), decoration(compiler, id, SpvDecorationBinding),
                            decoration(compiler, id, SpvDecorationLocation), type, declaredSize));
                    if (result.size() > MAX_ITEMS) throw new IllegalArgumentException("Reflection resource budget exceeded");
                }
            }
            return new Module(entries, result);
        } finally {
            if (context != 0) spvc_context_destroy(context);
            MemoryUtil.memFree(code);
        }
    }

    private static Type readType(long context, long compiler, int typeId, int depth, int[] budget) {
        if (depth >= 64 || --budget[0] < 0) throw new IllegalArgumentException("Reflection type depth/item budget exceeded");
        long type = spvc_compiler_get_type_handle(compiler, typeId);
        if (type == 0) throw new IllegalArgumentException("SPIRV-Cross returned no type for ID " + typeId);
        var dimensions = new ArrayList<ArrayDimension>();
        int dimensionCount = boundedCount(spvc_type_get_num_array_dimensions(type), "array dimensions");
        if (dimensionCount > 64) throw new IllegalArgumentException("Reflection array depth exceeded");
        for (int i = 0; i < dimensionCount; i++) dimensions.add(new ArrayDimension(
                spvc_type_array_dimension_is_literal(type, i), Integer.toUnsignedLong(spvc_type_get_array_dimension(type, i))));
        var members = new ArrayList<Member>();
        int memberCount = boundedCount(spvc_type_get_num_member_types(type), "members");
        int baseId = spvc_type_get_base_type_id(type);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var value = stack.mallocInt(1);
            for (int i = 0; i < memberCount; i++) {
                Type memberType = readType(context, compiler, spvc_type_get_member_type(type, i), depth + 1, budget);
                Integer offset = memberDecoration(compiler, baseId, i, SpvDecorationOffset);
                Integer arrayStride = null;
                if (offset != null && !memberType.arrayDimensions().isEmpty()) {
                    check(context, spvc_compiler_type_struct_member_array_stride(compiler, type, i, value), "read array stride");
                    arrayStride = value.get(0);
                }
                members.add(new Member(spvc_compiler_get_member_name(compiler, baseId, i), memberType, offset,
                        arrayStride, memberDecoration(compiler, baseId, i, SpvDecorationMatrixStride),
                        spvc_compiler_has_member_decoration(compiler, baseId, i, SpvDecorationRowMajor)));
            }
        }
        return new Type(spvc_type_get_basetype(type), spvc_type_get_bit_width(type), spvc_type_get_vector_size(type),
                spvc_type_get_columns(type), dimensions, members);
    }

    private static Integer decoration(long compiler, int id, int decoration) {
        return spvc_compiler_has_decoration(compiler, id, decoration) ? spvc_compiler_get_decoration(compiler, id, decoration) : null;
    }
    private static Integer memberDecoration(long compiler, int id, int member, int decoration) {
        return spvc_compiler_has_member_decoration(compiler, id, member, decoration)
                ? spvc_compiler_get_member_decoration(compiler, id, member, decoration) : null;
    }
    private static int boundedCount(long count, String what) {
        if (count < 0 || count > MAX_ITEMS) throw new IllegalArgumentException("Reflection " + what + " budget exceeded");
        return (int) count;
    }
    private static void check(long context, int status, String operation) {
        if (status != SPVC_SUCCESS) throw new IllegalArgumentException("SPIRV-Cross could not " + operation + ": "
                + spvc_context_get_last_error_string(context));
    }
    private static void checkFraming(byte[] spirv) {
        if (spirv.length < 20 || spirv.length > MAX_BYTES || (spirv.length & 3) != 0)
            throw new IllegalArgumentException("SPIR-V length must be word-aligned and between 20 bytes and 64 MiB");
        var words = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        if (words.get(0) != 0x07230203 || words.get(4) != 0) throw new IllegalArgumentException("Invalid SPIR-V magic/schema");
        int version = words.get(1), bound = words.get(3);
        if (version < 0x10000 || version > 0x10600 || (version & 0xff) != 0)
            throw new IllegalArgumentException("Unsupported SPIR-V version");
        if (bound < 1 || bound > MAX_IDS) throw new IllegalArgumentException("SPIR-V ID bound exceeds reflection budget");
        for (int position = 5; position < words.limit();) {
            int length = words.get(position) >>> 16;
            if (length == 0 || length > words.limit() - position) throw new IllegalArgumentException("Truncated/zero-length SPIR-V instruction at word " + position);
            position += length;
        }
    }
}
