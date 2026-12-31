package dev.unifiedrenderer.shader;

import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import dev.unifiedrenderer.compiler.SpirvReflection;
import java.nio.file.Path;
import java.util.*;
import static org.lwjgl.util.spvc.Spvc.*;

/** Offline, read-only pack input -> source selection -> translation -> native compiler audit.
 * No pack program is executed and no game configuration, source or saved option is written.
 */
public final class ShaderCompilationAudit {
    private ShaderCompilationAudit() { }

    /** Cross-check the predicted std140 member ABI against independently compiled SPIR-V. */
    public static void verifyUniformLayout(LegacyShaderTranslator.UniformBlock expected, SpirvReflection.Module module) {
        verifyUniformLayout(expected, module, UniformLayout.EXACT);
    }

    public enum UniformLayout { EXACT, OPTIMIZED_SUBSET }

    /** Optimized modules may drop unused members, but cannot change any retained host byte address or type. */
    public static void verifyUniformLayout(LegacyShaderTranslator.UniformBlock expected, SpirvReflection.Module module,
                                           UniformLayout layout) {
        Objects.requireNonNull(layout, "uniform layout mode");
        var blocks = module.resources().stream().filter(resource -> resource.kind() == SpirvReflection.Kind.UNIFORM_BUFFER).toList();
        if (expected.members().isEmpty()) {
            if (!blocks.isEmpty()) throw new IllegalArgumentException("Unexpected reflected uniform buffer");
            return;
        }
        if (layout == UniformLayout.OPTIMIZED_SUBSET && blocks.isEmpty()) return;
        if (blocks.size() != 1) throw new IllegalArgumentException("Expected exactly one translated uniform buffer");
        var actual = blocks.getFirst();
        if (!actual.name().equals(expected.name()) || !Objects.equals(actual.binding(), expected.binding()) || !Objects.equals(actual.descriptorSet(), expected.descriptorSet())
                || actual.declaredStructSize() == null || actual.declaredStructSize() <= 0 || actual.declaredStructSize() > expected.byteSize())
            throw new IllegalArgumentException("Compiled uniform buffer binding/extent differs from the host contract");
        var source = new HashMap<String, LegacyShaderTranslator.UniformMember>();
        for (var member : expected.members()) if (source.put(member.name(), member) != null)
            throw new IllegalArgumentException("Duplicate source uniform member: " + member.name());
        if (actual.type().members().isEmpty() || (layout == UniformLayout.EXACT && actual.type().members().size() != source.size()))
            throw new IllegalArgumentException("Compiled uniform member count differs or member names are duplicated");
        for (var reflected : actual.type().members()) {
            var member = source.remove(reflected.name());
            if (member == null || !Objects.equals(reflected.offset(), member.offset()) || reflected.rowMajor()
                    || (member.arrayStride() != 0 && !Objects.equals(reflected.arrayStride(), member.arrayStride()))
                    || (member.matrixStride() != 0 && !Objects.equals(reflected.matrixStride(), member.matrixStride()))
                    || reflected.type().columns() != member.type().columns() || reflected.type().vectorSize() != member.type().rows()
                    || !matchingValueType(member.type(), reflected.type()))
                throw new IllegalArgumentException("Compiled uniform layout mismatch: " + reflected.name());
        }
    }
    private static boolean matchingValueType(LegacyShaderTranslator.ValueType expected, SpirvReflection.Type actual) {
        String name = expected.glslType();
        int base = name.equals("int") || name.startsWith("ivec") ? SPVC_BASETYPE_INT32
                : name.equals("uint") || name.startsWith("uvec") || name.equals("bool") || name.startsWith("bvec")
                ? SPVC_BASETYPE_UINT32 : SPVC_BASETYPE_FP32;
        // Vulkan buffer booleans are lowered to 32-bit integers by Shaderc/glslang.
        if (actual.baseType() != base || actual.bitWidth() != 32 || !actual.members().isEmpty()) return false;
        var dimensions = actual.arrayDimensions();
        return expected.arrayLength() == 0 ? dimensions.isEmpty()
                : dimensions.size() == 1 && dimensions.getFirst().literal() && dimensions.getFirst().value() == expected.arrayLength();
    }
    private static Path argument(String[] args, int index) throws Exception {
        return args.length <= index || args[index].equals("-") ? null : Path.of(args[index]).toRealPath();
    }
}
