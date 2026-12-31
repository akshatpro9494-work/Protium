package dev.unifiedrenderer.integration.plain;

import dev.unifiedrenderer.game.Terrain;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import net.minecraft.resources.Identifier;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Turns the game's terrain shaders into a mesh shader and its fragment shader. The game's code stays as it is, also that of a
 * resource pack: only its interface is written anew. Anything unknown in it is refused, and the usual draws stay.
 */
final class PlainMeshShader {
    static final int CLUSTER_QUADS = Integer.getInteger("unifiedrenderer.plainClusterQuads", TerrainMeshShader.CLUSTER_QUADS);
    /** The names of the game's uniforms, at the binding of their place in this list; the renderer's own buffers follow. */
    static final List<String> UNIFORMS = List.of("Projection", "Fog", "Globals", "TerrainUniform", "Sampler0", "Sampler2");
    static final int FIRST_TEXTURE = 4, QUADS = 6, ROWS = 7, COMMANDS = 8, FARTHEST = 9, BINDINGS = 10;
    /** First command, mode, this frame, the last one, width and height. */
    static final int PUSH_BYTES = 6 * Integer.BYTES;
    /** For names that only branches the compiler drops may use. */
    private static final int UNKNOWN = 63;

    private static final Pattern BLOCK = Pattern.compile("layout\\s*\\(\\s*std140\\s*\\)\\s*uniform\\s+(\\w+)"),
            SAMPLER = Pattern.compile("(?m)^[ \\t]*uniform\\s+(\\w*sampler\\w+)\\s+(\\w+)"),
            OUTPUT = Pattern.compile("(?m)^[ \\t]*layout\\s*\\(\\s*location\\s*=\\s*(\\d+)\\s*\\)\\s*(flat\\s+)?out\\s+(\\w+)\\s+(\\w+)\\s*;"),
            INPUT = Pattern.compile("(?m)^[ \\t]*layout\\s*\\(\\s*location\\s*=\\s*\\d+\\s*\\)\\s*in\\s+(\\w+\\s+\\w+)\\s*;"),
            VERSION = Pattern.compile("(?m)^#version.*$"), MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*\\)");

    private static final String PUSH = "layout(push_constant) uniform PlainPush{uint firstCommand,mode,frame,lastFrame;ivec2 size;};\n";

    record Programs(byte[] mesh, byte[] fragment) {}
    /** The game's terrain shaders with everything they include. */
    record Sources(String vertex, String fragment) {}

    private PlainMeshShader() {}

    /** While the game's sources are open; null when something is missing or unknown. */
    static Sources sources(ShaderSource sources, Identifier shader) {
        String vertex = Terrain.source(sources, shader, ShaderType.VERTEX), fragment = Terrain.source(sources, shader, ShaderType.FRAGMENT);
        if (vertex != null) vertex = Terrain.smallInputs(vertex);
        return vertex == null || fragment == null ? null : new Sources(vertex, fragment);
    }

    /** @return null when the shaders use something that this does not know */
    static Programs compile(VulkanShaderCompiler compiler, Sources sources, RenderPipeline pipeline) {
        var mesh = module(compiler, VulkanShaderCompiler.Stage.MESH, pipeline, mesh(sources.vertex, defines(pipeline)));
        var pixels = module(compiler, VulkanShaderCompiler.Stage.FRAGMENT, pipeline, interfaces(VERSION.matcher(sources.fragment).replaceFirst("#version 460\n" + defines(pipeline))));
        return mesh == null || pixels == null ? null : new Programs(mesh, pixels);
    }

    static byte[] task(VulkanShaderCompiler compiler) {
        return compiler.compile("Protium", "plain-terrain.task", VulkanShaderCompiler.Stage.TASK, task(), VulkanShaderCompiler.Optimization.SIZE).spirv();
    }

    static String task() {
        return TerrainMeshShader.task(new TerrainMeshShader.Host(CLUSTER_QUADS, TerrainMeshShader.fill("""
                layout(std140,set=0,binding=0) uniform Projection{mat4 ProjMat;};
                layout(std140,set=0,binding=2) uniform Globals{ivec3 CameraBlockPos;float GlintAlpha;vec3 CameraOffset;float GameTime;};
                layout(std140,set=0,binding=3) uniform TerrainUniform{mat4 ModelViewMat;};
                layout(std430,set=0,binding=%d) buffer TerrainWords{uint terrainWords[];};
                layout(std430,set=0,binding=%d) readonly buffer TerrainRows{ivec4 terrainRows[];};
                layout(std430,set=0,binding=%d) readonly buffer TerrainCommands{uvec4 terrainCommands[];};
                layout(std430,set=0,binding=%d) readonly buffer TerrainFarthest{float farthest[];};
                const float room=0.0;
                """, QUADS, ROWS, COMMANDS, FARTHEST) + PUSH, "ProjMat*ModelViewMat", "vec3(terrainRows[row].xyz-CameraBlockPos)+CameraOffset",
                "p.z/p.w+0.0000005"));
    }

    private static byte[] module(VulkanShaderCompiler compiler, VulkanShaderCompiler.Stage stage, RenderPipeline pipeline, String source) {
        var code = compiler.compile("Minecraft", pipeline.getLocation() + " as " + stage, stage, source, VulkanShaderCompiler.Optimization.SIZE).spirv();
        return knows(code) ? code : null;
    }

    private static String defines(RenderPipeline pipeline) {
        var result = new StringBuilder("#define RENDERPEARL_DEPTH_IS_ZERO_TO_ONE\n");
        pipeline.getShaderDefines().values().forEach((name, value) -> result.append("#define ").append(name).append(' ').append(value).append('\n'));
        pipeline.getShaderDefines().flags().forEach(name -> result.append("#define ").append(name).append('\n'));
        return result.toString();
    }

    /** Gives every uniform its binding. */
    private static String interfaces(String source) {
        source = BLOCK.matcher(source).replaceAll(found -> "layout(std140,set=0,binding=" + binding(found.group(1)) + ") uniform " + found.group(1));
        return SAMPLER.matcher(source).replaceAll(found -> "layout(set=0,binding=" + binding(found.group(2)) + ") uniform " + found.group(1) + " " + found.group(2));
    }

    private static int binding(String name) {
        int at = UNIFORMS.indexOf(name);
        return at < 0 ? UNKNOWN : at;
    }

    /** Whether every binding that is left after compiling is one of ours. */
    private static boolean knows(byte[] spirv) {
        var words = ByteBuffer.wrap(spirv).order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int at = 5; at < words.limit(); at += words.get(at) >>> 16) {
            // OpDecorate with the decoration Binding.
            if ((words.get(at) & 0xffff) == 71 && words.get(at + 2) == 33 && words.get(at + 3) >= BINDINGS) return false;
        }
        return true;
    }

    /** The vertex shader runs once for each corner; its inputs and outputs become variables. */
    private static String mesh(String vertex, String defines) {
        var results = new StringBuilder();
        String source = interfaces(INPUT.matcher(vertex).replaceAll("$1;"));
        source = OUTPUT.matcher(source).replaceAll(found -> {
            String name = found.group(4), flat = found.group(2) == null ? "" : "flat ";
            results.append("plainCorner_").append(name).append("[i]=").append(name).append(";\n");
            return found.group(3) + " " + name + ";\nlayout(location=" + found.group(1) + ") " + flat + "out " + found.group(3) + " plainCorner_" + name + "[];";
        });
        source = MAIN.matcher(source.replaceAll("\\bgl_Position\\b", "plainCorner")).replaceFirst("void plainMain()");
        String head = TerrainMeshShader.fill("""
                #version 460
                #extension GL_EXT_mesh_shader : require
                layout(local_size_x=%d) in;
                layout(triangles,max_vertices=%d,max_primitives=%d) out;
                layout(std430,set=0,binding=%d) readonly buffer PlainQuads{uvec4 plainWords[];};
                layout(std430,set=0,binding=%d) readonly buffer PlainRows{ivec4 plainRows[];};
                vec4 plainCorner;
                """, CLUSTER_QUADS * 4, CLUSTER_QUADS * 4, CLUSTER_QUADS * 2, QUADS, ROWS) + TerrainMeshShader.PAYLOAD;
        String main = TerrainMeshShader.fill("""

                void main(){
                uint cluster=terrainTask.clusters[gl_WorkGroupID.x],quads=min(%du,terrainTask.quads-cluster*%du),i=gl_LocalInvocationIndex;
                SetMeshOutputsEXT(quads*4u,quads*2u);
                if(i<quads*2u)gl_PrimitiveTriangleIndicesEXT[i]=(i>>1)*4u+((i&1u)==0u?uvec3(0,1,2):uvec3(2,3,0));
                if(i>=quads*4u)return;
                uvec4 word=plainWords[terrainTask.firstQuad+cluster*%du+i];
                ivec4 row=plainRows[terrainTask.row];
                PlainPosition=uvec4(word.x&65535u,word.x>>16,word.y&65535u,word.y>>16);
                Color=unpackUnorm4x8(word.z);
                PlainTexture=uvec2(word.w&65535u,word.w>>16);
                ChunkPosition=row.xyz;
                ChunkVisibility=intBitsToFloat(row.w);
                plainMain();
                gl_MeshVerticesEXT[i].gl_Position=plainCorner;
                """, CLUSTER_QUADS, CLUSTER_QUADS, CLUSTER_QUADS * 4) + results + "}\n";
        return head + defines + VERSION.matcher(source).replaceFirst("") + main;
    }
}
