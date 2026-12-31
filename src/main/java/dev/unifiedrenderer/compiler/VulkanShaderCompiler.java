package dev.unifiedrenderer.compiler;

import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.system.MemoryUtil;
import static org.lwjgl.util.shaderc.Shaderc.*;

/** Compiles already Vulkan-compatible GLSL. Does not translate OptiFine/Iris semantics. */
public final class VulkanShaderCompiler implements AutoCloseable {
    // Exact Minecraft 26.3 VulkanInstance application API contract, independent of physical GPU version.
    public static final String TARGET_ENVIRONMENT = "vulkan1.2";
    public static final int SPIRV_VERSION = 0x00010500;
    public enum Optimization { NONE, SIZE }
    public enum Stage {
        VERTEX(shaderc_vertex_shader), FRAGMENT(shaderc_fragment_shader), COMPUTE(shaderc_compute_shader),
        TASK(shaderc_task_shader), MESH(shaderc_mesh_shader);
        private final int kind;
        Stage(int kind) { this.kind = kind; }
    }
    public record Module(byte[] spirv, String diagnostics) {
        public Module { spirv = spirv.clone(); }
        @Override public byte[] spirv() { return spirv.clone(); }
    }
    private long compiler = shaderc_compiler_initialize();
    public VulkanShaderCompiler() {
        if (compiler == 0) throw new IllegalStateException("Shaderc initialization failed; verify game native libraries.");
    }
    public synchronized Module compile(String pack, String sourceName, Stage stage, String source) {
        return compile(pack,sourceName,stage,source,Optimization.NONE);
    }
    public synchronized Module compile(String pack, String sourceName, Stage stage, String source, Optimization optimization) {
        if (compiler == 0) throw new IllegalStateException("Compiler is closed");
        Objects.requireNonNull(pack); Objects.requireNonNull(sourceName); Objects.requireNonNull(stage); Objects.requireNonNull(source);
        Objects.requireNonNull(optimization);
        if (source.length() > 16 * 1024 * 1024) throw new IllegalArgumentException("Expanded shader exceeds 16 MiB character limit");
        if (sourceName.length() > 4096 || sourceName.indexOf('\0') >= 0 || source.indexOf('\0') >= 0)
            throw new IllegalArgumentException("Shader source identity is too long or input contains NUL");
        long options = shaderc_compile_options_initialize();
        if (options == 0) throw new IllegalStateException("Shaderc options allocation failed");
        long result = 0;
        ByteBuffer sourceBytes = null, nameBytes = null, entryBytes = null;
        try {
            shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_2);
            shaderc_compile_options_set_target_spirv(options, shaderc_spirv_version_1_5);
            shaderc_compile_options_set_optimization_level(options, optimization == Optimization.SIZE
                    ? shaderc_optimization_level_size : shaderc_optimization_level_zero);
            shaderc_compile_options_set_generate_debug_info(options);
            // Expanded packs can be megabytes. The CharSequence overload uses LWJGL's small MemoryStack.
            sourceBytes = MemoryUtil.memUTF8(ZeroedVariables.apply(SineRandom.replace(source)), false);
            nameBytes = MemoryUtil.memUTF8(sourceName, true);
            entryBytes = MemoryUtil.memUTF8("main", true);
            result = shaderc_compile_into_spv(compiler, sourceBytes, stage.kind, nameBytes, entryBytes, options);
            if (result == 0) throw new IllegalStateException("Shaderc returned no result for " + pack + ":" + sourceName);
            String diagnostic = shaderc_result_get_error_message(result);
            if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
                throw new IllegalArgumentException("Pack=" + pack + ", stage=" + stage + ", source=" + sourceName
                    + "\n" + diagnostic + "\nInput must already use Vulkan GLSL descriptor layouts, interface locations, and supported built-ins."
                    + " Resolve the reported source or explicit translation/host-interface contract; do not change user quality settings to suppress this error.");
            ByteBuffer bytes = shaderc_result_get_bytes(result);
            if (bytes == null || bytes.remaining() < 20 || (bytes.remaining() & 3) != 0)
                throw new IllegalStateException("Shaderc returned malformed SPIR-V length");
            byte[] owned = new byte[bytes.remaining()];
            bytes.get(owned);
            int version=java.nio.ByteBuffer.wrap(owned).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(4);
            if (version != SPIRV_VERSION) throw new IllegalStateException("SPIR-V version differs from the game application target");
            return new Module(owned, diagnostic);
        } finally {
            if (result != 0) shaderc_result_release(result);
            MemoryUtil.memFree(entryBytes);
            MemoryUtil.memFree(nameBytes);
            MemoryUtil.memFree(sourceBytes);
            shaderc_compile_options_release(options);
        }
    }
    @Override public synchronized void close() {
        if (compiler != 0) { shaderc_compiler_release(compiler); compiler = 0; }
    }
}
