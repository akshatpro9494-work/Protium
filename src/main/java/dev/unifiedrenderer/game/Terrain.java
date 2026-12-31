package dev.unifiedrenderer.game;

import java.util.regex.Matcher;
import com.mojang.blaze3d.vertex.SectionBufferBuilder;
import com.mojang.renderpearl.api.GpuFormat;
import java.nio.ByteBuffer;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.IndexType;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.blaze3d.pipeline.ShaderSource;
import com.mojang.renderpearl.api.pipeline.ShaderType;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender;
import net.minecraft.resources.Identifier;
import org.joml.Matrix4fc;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.util.shaderc.ShadercIncludeResult;

import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** How the game is given terrain to draw, and its shaders for that. See {@link Gpu}. */
public final class Terrain {
    private static final Pattern INCLUDE = Pattern.compile("(?m)^[ \\t]*#include[ \\t]*<([^>]+)>[ \\t]*$");

    /** Draws that share their buffers: {@code count} commands of five numbers. @param indices null for quads in order */
    public record Draws(GpuBufferSlice vertices, GpuBufferSlice indices, IndexType type, GpuBufferSlice commands, int count) {}

    private Terrain() {}

    /** How far the game moves a block in its mesh to store it in less room: it keeps fifteenths, which plants do not stand on. */
    public static final float ROUNDING = 1f / 30 + 1e-4f;

    /** A built layer is read in this form: position, color, texture and light. */
    public static final int VERTEX_BYTES = 28;
    /** What a buffer of our own needs so that the terrain shaders can read vertices from it. */
    public static final int VERTICES = GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER;

    /** A row for each section; the game's own has the places of its two kinds of data behind these. */
    private static final VertexFormat ROWS = VertexFormat.builder(1).addAttribute("ChunkPosition", GpuFormat.RGB32_SINT).addAttribute("ChunkVisibility", GpuFormat.R32_FLOAT).build();
    private static final Pattern READ = Pattern.compile("\\bVertexData\\s+(\\w+)\\s*=\\s*decodeVertex\\s*\\(\\s*TerrainVertexBuffer\\s*,\\s*BufferStartOffsets\\s*,\\s*gl_VertexIndex\\s*\\)\\s*;"),
            OFFSETS = Pattern.compile("layout\\s*\\(\\s*location\\s*=\\s*\\d+\\s*\\)\\s*in\\s+ivec2\\s+BufferStartOffsets\\s*;");
    private static final String INPUTS = """
            layout(location = 2) in uvec4 PlainPosition;
            layout(location = 3) in vec4 Color;
            layout(location = 4) in uvec2 PlainTexture;
            """, FETCHED = "uvec4 PlainPosition;\nvec4 Color;\nuvec2 PlainTexture;\n", FETCH = """
            uvec4 plainWords = texelFetch(TerrainVertexBuffer, gl_VertexIndex);
                PlainPosition = uvec4(plainWords.x & 65535u, plainWords.x >> 16, plainWords.y & 65535u, plainWords.y >> 16);
                Color = unpackUnorm(plainWords.z);
                PlainTexture = uvec2(plainWords.w & 65535u, plainWords.w >> 16);
                """;

    /** One thread's copy of a layer in the form of {@link #VERTEX_BYTES}. */
    private static final class Copy {
        long address;
        int capacity;

        long room(int bytes) {
            if (capacity < bytes) address = MemoryUtil.nmemReallocChecked(address, capacity = bytes + bytes / 2);
            return address;
        }
    }

    private static final ThreadLocal<Copy> COPY = ThreadLocal.withInitial(Copy::new);

    /**
     * The vertices of a layer the game has built, in the form of {@link #VERTEX_BYTES} and until this thread asks for the next. The
     * game keeps a short record for each face, and behind all of them every model face once.
     */
    public static ByteBuffer vertices(MeshData mesh, ChunkSectionLayer layer) {
        int faces = mesh.drawState().vertexCount() / 4, record = layer.vertexBufferFaceSize(), model = layer.vertexBufferBakedFaceSize(), corner = model / 4;
        var data = mesh.vertexBuffer();
        if (record < 24 || corner < 20 || data.remaining() < (long) faces * record) throw new IllegalStateException("The terrain vertices of the game are not the known ones");
        long from = MemoryUtil.memAddress(data), models = from + (long) faces * record, start = COPY.get().room(4 * faces * VERTEX_BYTES), to = start;
        for (int face = 0; face < faces; face++, from += record) {
            int place = MemoryUtil.memGetInt(from), shades = MemoryUtil.memGetInt(from + 8);
            float x = SectionBufferBuilder.unpackPositionChannel(place & 0xff), y = SectionBufferBuilder.unpackPositionChannel(place >>> 8 & 0xff),
                    z = SectionBufferBuilder.unpackPositionChannel(place >>> 16 & 0xff);
            // Red, green and blue are the three bytes behind the place.
            int tint = MemoryUtil.memGetInt(from + 4) >>> 8;
            long lights = MemoryUtil.memGetLong(from + 12), shape = models + (long) MemoryUtil.memGetInt(from + 20) * model;
            for (int i = 0; i < 4; i++, to += VERTEX_BYTES, shape += corner) {
                int shade = shades >>> 8 * i & 0xff, light = (int) (lights >>> 16 * i) & 0xffff;
                MemoryUtil.memPutFloat(to, x + MemoryUtil.memGetFloat(shape));
                MemoryUtil.memPutFloat(to + 4, y + MemoryUtil.memGetFloat(shape + 4));
                MemoryUtil.memPutFloat(to + 8, z + MemoryUtil.memGetFloat(shape + 8));
                MemoryUtil.memPutInt(to + 12, 0xff000000 | (tint & 0xff) * shade / 255 | (tint >>> 8 & 0xff) * shade / 255 << 8 | (tint >>> 16 & 0xff) * shade / 255 << 16);
                MemoryUtil.memPutLong(to + 16, MemoryUtil.memGetLong(shape + 12));
                MemoryUtil.memPutInt(to + 24, light & 0xff | light >>> 8 << 16);
            }
        }
        return MemoryUtil.memByteBuffer(start, 4 * faces * VERTEX_BYTES);
    }

    /** Tells the pipeline for small vertices what the draws bind: only the rows, for the vertices come out of the buffer of texels. */
    public static void bind(RenderPipeline.Builder builder, RenderPipeline game, VertexFormat small) { builder.withVertexBinding(0, ROWS); }

    /** The game's terrain vertex shader with its inputs read from small vertices, one texel each, or null when it is written in an unknown way. */
    public static String small(String source) { return small(source, FETCHED, FETCH); }

    /** The same for a shader that has the inputs as variables. */
    public static String smallInputs(String source) { return small(source, INPUTS, ""); }

    private static String small(String source, String inputs, String before) {
        var offsets = OFFSETS.matcher(source);
        if (!offsets.find()) return null;
        source = offsets.replaceFirst(Matcher.quoteReplacement(inputs));
        var read = READ.matcher(source);
        if (!read.find()) return null;
        return read.replaceFirst(before + "VertexData $1 = VertexData(vec3(PlainPosition.xyz) * (1.0 / 2048.0) - 8.0, Color, vec2(PlainTexture) * (1.0 / 65536.0), vec2(PlainPosition.w & 255u, PlainPosition.w >> 8) / 255.0);");
    }

    /** The game's pipelines for solid and for cutout terrain that read the place of a section from a row of a second buffer. */
    public static List<RenderPipeline> opaque() { return List.of(ChunkSectionLayer.SOLID.pipeline(true, false, false, false, null, false), ChunkSectionLayer.CUTOUT.pipeline(true, false, false, false, null, false)); }

    /** What every terrain draw of a frame shares: the model view and the size of the atlas. */
    public static GpuBufferSlice transform(Matrix4fc view, GpuTextureView atlas) {
        return RenderSystem.getDynamicUniforms().writeTerrainTransform(view, atlas.getWidth(0), atlas.getHeight(0));
    }

    /** What the game draws as the terrain of a frame. @param indices how many the largest draw in order needs */
    public static ChunkSectionsToRender frame(GpuBufferSlice transform, Map<ChunkSectionLayer, List<Draws>> layers, int indices, GpuBufferSlice rows, GpuTextureView atlas) {
        if (indices != 0) RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).requestIndexCount(indices);
        var game = new EnumMap<ChunkSectionLayer, List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>>(ChunkSectionLayer.class);
        layers.forEach((layer, draws) -> game.put(layer, draws.stream().map(each ->
                new ChunkSectionsToRender.GpuMultiDrawIndexedIndirect(each.vertices(), each.indices(), each.type(), each.commands(), each.count())).toList()));
        return new ChunkSectionsToRender.DrawIndirect(transform, game, indices, rows);
    }

    /** A shader of the game with everything it includes; null when something is missing. */
    public static String source(ShaderSource sources, Identifier shader, ShaderType type) {
        var source = sources.getShader(shader, type);
        return source == null ? null : include(sources, source, 0);
    }

    private static String include(ShaderSource sources, String source, int depth) {
        var includes = INCLUDE.matcher(source);
        var result = new StringBuilder();
        while (includes.find()) {
            var id = Identifier.tryParse(includes.group(1));
            var found = id == null || depth == 8 ? null : sources.getInclude(id);
            var text = found == null ? null : include(sources, content(found.includeResultPtr()), depth + 1);
            if (text == null) return null;
            // Not every file of the game guards itself, and the game includes each file once.
            String guard = "UR_INCLUDED_" + id.toString().replaceAll("\\W", "_").toUpperCase(Locale.ROOT);
            includes.appendReplacement(result, "");
            result.append("#ifndef ").append(guard).append("\n#define ").append(guard).append('\n').append(text).append("\n#endif\n");
        }
        return includes.appendTail(result).toString();
    }

    /** The text does not end with a zero, but content() of the struct looks for one. */
    private static String content(long include) {
        return MemoryUtil.memUTF8(MemoryUtil.memGetAddress(include + ShadercIncludeResult.CONTENT), (int) MemoryUtil.memGetAddress(include + ShadercIncludeResult.CONTENT_LENGTH));
    }
}
