package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Pipelines;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.VertexFormat;
import dev.unifiedrenderer.compiler.SpirvReflection;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.integration.scene.LegacyTerrainAttributes;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.*;

/** Turns the game's feature vertices into the attributes that pack programs read. */
final class FeatureGeometry {
    static final int STRIDE = 33 * Float.BYTES;
    /** With the tangent, which only programs that derive normals from textures read. */
    static final int TANGENT_STRIDE = STRIDE + 4 * Float.BYTES;
    private static final int LIGHT = 32, COLOR = 48, NORMAL = 64, MATERIAL = 76, MID_BLOCK = 92, MID_TEXTURE = 108, OVERLAY = 124;
    private static final Map<String, Integer> OFFSETS = Map.of("urTranslator_vertex", 0, "urTranslator_texCoord0", 16,
            "urTranslator_texCoord1", LIGHT, "urTranslator_color", COLOR, "urTranslator_normal", NORMAL, "mc_Entity", MATERIAL,
            "at_midBlock", MID_BLOCK, "mc_midTexCoord", MID_TEXTURE, "urEntityOverlayUv", OVERLAY, "at_tangent", STRIDE);

    private FeatureGeometry() {}

    static List<GraphicsPipelines.Attribute> attributes(PackPrepareProgram.Stage vertex) {
        return vertex.usage().active().stream().map(input -> input.declaration())
                .filter(input -> input.kind() == SpirvReflection.Kind.INPUT)
                .map(input -> {
                    var instance = ResidentTerrain.instanceAttribute(input.name(), input.location());
                    return instance != null ? instance : new GraphicsPipelines.Attribute(input.location(), switch (input.name()) {
                        case "urTranslator_normal" -> VK_FORMAT_R32G32B32_SFLOAT;
                        case "urEntityOverlayUv" -> VK_FORMAT_R32G32_SINT;
                        default -> VK_FORMAT_R32G32B32A32_SFLOAT;
                    }, java.util.Objects.requireNonNull(OFFSETS.get(input.name()), "Unknown feature vertex input " + input.name()));
                }).toList();
    }

    static boolean readsTangent(PackPrepareProgram.Stage vertex) {
        return vertex.usage().active().stream().anyMatch(input -> input.declaration().kind() == SpirvReflection.Kind.INPUT
                && input.declaration().name().equals("at_tangent"));
    }

    /**
     * @param stride {@link #STRIDE}, or {@link #TANGENT_STRIDE} for a program that reads the tangent
     * @param time   the pack's frameTimeCounter, which moves the portal texture
     */
    static byte[] convert(GameFeatureInputs.FeatureDraw source, int stride, boolean sorted, float time) {
        var format = Pipelines.of(source.type()).getVertexFormatBinding(0);
        // The game sorts only quads.
        var vertices = sorted && source.sorted() && source.route().shape() != dev.unifiedrenderer.integration.scene.FeatureRoutes.Shape.TRIANGLES ? sortedBackToFront(source.vertices(), format.getVertexSize()) : source.vertices();
        var shape = source.route().shape();
        byte[] converted = switch (shape) {
            case MODEL -> geometry(vertices, format, stride);
            case PLAIN -> specialGeometry(vertices, format, stride, false, 0);
            case TRIANGLES -> specialGeometry(quads(vertices, format.getVertexSize()), format, stride, false, 0);
            case TEXT -> specialGeometry(vertices, format, stride, true, source.light());
            case BLOCK -> blockGeometry(vertices, stride);
            case LINE -> lines(vertices, format, stride);
            case LEASH -> strip(vertices, format, stride);
            case PLATE -> plates(vertices, format, stride, source.light());
            case PORTAL -> portal(vertices, format, stride, time);
            case NONE -> throw new IllegalArgumentException("Not a model: " + Pipelines.of(source.type()).getLocation());
        };
        if (stride == TANGENT_STRIDE) switch (shape) {
            case MODEL, TEXT, PORTAL -> tangents(converted);
            default -> { }
        }
        return converted;
    }

    /** The attributes that name what is drawn. */
    record Ids(float entity, float block, float item) {}

    /**
     * Writes the vertices of several draws one after another where the GPU reads them.
     *
     * @param ids null for the attributes the scene has
     */
    static FrameMemory.Slice write(FrameMemory memory, List<GameFeatureInputs.FeatureDraw> sources, int stride, boolean sorted, float time, Ids ids) {
        boolean direct = stride == STRIDE;
        for (var source : sources) direct &= source.route().shape() == dev.unifiedrenderer.integration.scene.FeatureRoutes.Shape.MODEL;
        if (!direct) {
            var parts = new byte[sources.size()][];
            int bytes = 0;
            for (int i = 0; i < parts.length; i++) bytes += (parts[i] = convert(sources.get(i), stride, sorted, time)).length;
            var slice = memory.allocate(bytes, 16);
            var data = memory.data(slice);
            for (var part : parts) data.put(ids == null ? part : withIds(part, ids));
            return slice;
        }
        long vertices = 0;
        for (var source : sources) vertices += source.vertices().remaining() / Pipelines.of(source.type()).getVertexFormatBinding(0).getVertexSize();
        var slice = memory.allocate(vertices * STRIDE, 16);
        long to = org.lwjgl.system.MemoryUtil.memAddress(memory.data(slice));
        for (var source : sources) {
            var format = Pipelines.of(source.type()).getVertexFormatBinding(0);
            to = models(sorted && source.sorted() ? sortedBackToFront(source.vertices(), format.getVertexSize()) : source.vertices(), format, to, ids);
        }
        return slice;
    }

    private static byte[] withIds(byte[] vertices, Ids ids) {
        var data = ByteBuffer.wrap(vertices).order(ByteOrder.LITTLE_ENDIAN);
        for (int at = MATERIAL; at < vertices.length; at += STRIDE) data.putFloat(at, ids.entity).putFloat(at + 4, ids.block).putFloat(at + 8, ids.item);
        return vertices;
    }

    private static final float[] COLORS = new float[256], NORMALS = new float[256];
    static {
        for (int i = 0; i < 256; i++) {
            COLORS[i] = i / 255f;
            NORMALS[i] = Math.max(-1f, (byte) i / 127f);
        }
    }

    /** As {@link #geometry(ByteBuffer, VertexFormat, int)}, from first to last byte in order. @return the address after the last vertex */
    static long models(ByteBuffer source, VertexFormat format, long to, Ids ids) {
        int nativeStride = format.getVertexSize(), normal = format.getElement("Normal").offset();
        if (source.remaining() == 0 || source.remaining() % (nativeStride * 4) != 0)
            throw new IllegalArgumentException("Invalid live opaque entity vertex layout");
        float entity = ids == null ? 0 : ids.entity, block = ids == null ? 0 : ids.block, item = ids == null ? 0 : ids.item;
        for (int quad = source.position(); quad < source.limit(); quad += nativeStride * 4) {
            float midU = 0, midV = 0;
            for (int p = quad; p < quad + nativeStride * 4; p += nativeStride) {
                midU += source.getFloat(p + 16);
                midV += source.getFloat(p + 20);
            }
            midU *= 0.25f;
            midV *= 0.25f;
            for (int p = quad; p < quad + nativeStride * 4; p += nativeStride, to += STRIDE) {
                int light = source.getInt(p + 28), color = source.getInt(p + 12), direction = source.getInt(p + normal), overlay = source.getInt(p + 24);
                vector(to, source.getFloat(p), source.getFloat(p + 4), source.getFloat(p + 8), 1);
                vector(to + 16, source.getFloat(p + 16), source.getFloat(p + 20), 0, 1);
                vector(to + LIGHT, (short) light, light >> 16, 0, 1);
                vector(to + COLOR, COLORS[color & 255], COLORS[color >> 8 & 255], COLORS[color >> 16 & 255], COLORS[color >>> 24]);
                vector(to + NORMAL, NORMALS[direction & 255], NORMALS[direction >> 8 & 255], NORMALS[direction >> 16 & 255], entity);
                vector(to + MATERIAL + 4, block, item, 1, 0);
                vector(to + MID_BLOCK + 4, 0, 0, 1, midU);
                vector(to + MID_TEXTURE + 4, midV, 0, 1, 0);
                org.lwjgl.system.MemoryUtil.memPutInt(to + OVERLAY, (short) overlay);
                org.lwjgl.system.MemoryUtil.memPutInt(to + OVERLAY + 4, overlay >> 16);
            }
        }
        return to;
    }

    private static void vector(long to, float x, float y, float z, float w) {
        org.lwjgl.system.MemoryUtil.memPutFloat(to, x);
        org.lwjgl.system.MemoryUtil.memPutFloat(to + 4, y);
        org.lwjgl.system.MemoryUtil.memPutFloat(to + 8, z);
        org.lwjgl.system.MemoryUtil.memPutFloat(to + 12, w);
    }

    /**
     * Adds the direction in which the texture's u grows over each quad, by the first triangle and the first vertex's normal, in
     * the signed bytes of Iris's formats. Other shapes have no tangent there; blocks take theirs from {@link #blockGeometry}.
     */
    static void tangents(byte[] converted) {
        var data = ByteBuffer.wrap(converted).order(ByteOrder.LITTLE_ENDIAN);
        for (int a = 0; a < converted.length; a += 4 * TANGENT_STRIDE) {
            int b = a + TANGENT_STRIDE, c = b + TANGENT_STRIDE;
            float x = data.getFloat(a), y = data.getFloat(a + 4), z = data.getFloat(a + 8), u = data.getFloat(a + 16), v = data.getFloat(a + 20);
            float ex = data.getFloat(b) - x, ey = data.getFloat(b + 4) - y, ez = data.getFloat(b + 8) - z;
            float fx = data.getFloat(c) - x, fy = data.getFloat(c + 4) - y, fz = data.getFloat(c + 8) - z;
            float du = data.getFloat(b + 16) - u, dv = data.getFloat(b + 20) - v, eu = data.getFloat(c + 16) - u, ev = data.getFloat(c + 20) - v;
            float area = du * ev - eu * dv, factor = area == 0 ? 1 : 1 / area;
            float tx = factor * (ev * ex - dv * fx), ty = factor * (ev * ey - dv * fy), tz = factor * (ev * ez - dv * fz);
            float inverse = inverseLength(tx, ty, tz);
            tx *= inverse;
            ty *= inverse;
            tz *= inverse;
            float ux = factor * (du * fx - eu * ex), uy = factor * (du * fy - eu * ey), uz = factor * (du * fz - eu * ez);
            float nx = data.getFloat(a + NORMAL), ny = data.getFloat(a + NORMAL + 4), nz = data.getFloat(a + NORMAL + 8);
            boolean mirrored = ux * (ty * nz - tz * ny) + uy * (tz * nx - tx * nz) + uz * (tx * ny - ty * nx) < 0;
            for (int vertex = a; vertex < a + 4 * TANGENT_STRIDE; vertex += TANGENT_STRIDE)
                data.putFloat(vertex + STRIDE, packed(tx)).putFloat(vertex + STRIDE + 4, packed(ty)).putFloat(vertex + STRIDE + 8, packed(tz))
                        .putFloat(vertex + STRIDE + 12, mirrored ? -1 : 1);
        }
    }

    private static float inverseLength(float x, float y, float z) {
        float squared = x * x + y * y + z * z;
        return squared == 0 ? 1 : (float) (1 / Math.sqrt(squared));
    }

    static byte[] geometry(ByteBuffer source) { return geometry(source, DefaultVertexFormat.ENTITY, STRIDE); }

    /** @param format the entity format, or the one with the extra glint coordinates */
    static byte[] geometry(ByteBuffer source, VertexFormat format, int stride) {
        int nativeStride = format.getVertexSize(), normal = format.getElement("Normal").offset();
        if (source.remaining() == 0 || source.remaining() % (nativeStride * 4) != 0)
            throw new IllegalArgumentException("Invalid live opaque entity vertex layout");
        var data = ByteBuffer.allocate(source.remaining() / nativeStride * stride).order(ByteOrder.LITTLE_ENDIAN);
        for (int p = source.position(); p < source.limit(); p += nativeStride) {
            int output = data.position();
            vector(data, source.getFloat(p), source.getFloat(p + 4), source.getFloat(p + 8), 1);
            vector(data, source.getFloat(p + 16), source.getFloat(p + 20), 0, 1);
            vector(data, source.getShort(p + 28), source.getShort(p + 30), 0, 1);
            vector(data, color(source, p + 12), color(source, p + 13), color(source, p + 14), color(source, p + 15));
            for (int lane = 0; lane < 3; lane++) data.putFloat(Math.max(-1f, source.get(p + normal + lane) / 127f));
            // The selected non-terrain vertex path has no terrain material or quad-center attribute.
            vector(data, 0, 0, 0, 1);
            vector(data, 0, 0, 0, 1);
            int first = p - ((p - source.position()) / nativeStride % 4) * nativeStride;
            float midU = 0, midV = 0;
            for (int i = 0; i < 4; i++) {
                midU += source.getFloat(first + i * nativeStride + 16);
                midV += source.getFloat(first + i * nativeStride + 20);
            }
            vector(data, midU * 0.25f, midV * 0.25f, 0, 1);
            data.putInt(source.getShort(p + 24)).putInt(source.getShort(p + 26));
            data.position(output + stride);
        }
        return data.array();
    }

    /**
     * Chunk format vertices outside a chunk. As in Iris they have no block of their own: the material and the light
     * emission are -1, and the block center is measured from the origin and wraps in its signed bytes.
     */
    static byte[] blockGeometry(ByteBuffer source, int stride) {
        int nativeStride = DefaultVertexFormat.BLOCK.getVertexSize();
        if (source.remaining() == 0 || source.remaining() % (nativeStride * 4) != 0)
            throw new IllegalArgumentException("Invalid live block vertex layout");
        int uv = DefaultVertexFormat.BLOCK.getElement("UV0").offset(), light = DefaultVertexFormat.BLOCK.getElement("UV2").offset(),
                tint = DefaultVertexFormat.BLOCK.getElement("Color").offset();
        var data = ByteBuffer.allocate(source.remaining() / nativeStride * stride).order(ByteOrder.LITTLE_ENDIAN);
        var corners = new LegacyTerrainAttributes.Vertex[4];
        for (int quad = source.position(); quad < source.limit(); quad += nativeStride * 4) {
            for (int i = 0; i < 4; i++) {
                int p = quad + i * nativeStride;
                corners[i] = new LegacyTerrainAttributes.Vertex(source.getFloat(p), source.getFloat(p + 4), source.getFloat(p + 8),
                        source.getFloat(p + uv), source.getFloat(p + uv + 4));
            }
            // A quad without an area has no face normal and draws nothing.
            var face = LegacyTerrainAttributes.derive(corners[0], corners[1], corners[2], corners[3]).quad().orElse(null);
            for (int i = 0; i < 4; i++) {
                int p = quad + i * nativeStride, output = data.position();
                var corner = corners[i];
                vector(data, corner.x(), corner.y(), corner.z(), 1);
                vector(data, corner.u(), corner.v(), 0, 1);
                vector(data, source.getShort(p + light), source.getShort(p + light + 2), 0, 1);
                vector(data, color(source, p + tint), color(source, p + tint + 1), color(source, p + tint + 2), color(source, p + tint + 3));
                if (face != null) data.putFloat(packed(face.normal().x())).putFloat(packed(face.normal().y())).putFloat(packed(face.normal().z()));
                data.position(output + MATERIAL);
                vector(data, -1, -1, 0, 1);
                vector(data, (byte) (int) ((0.5f - corner.x()) * 64), (byte) (int) ((0.5f - corner.y()) * 64), (byte) (int) ((0.5f - corner.z()) * 64), -1);
                if (face != null) vector(data, face.midpointUv().x(), face.midpointUv().y(), 0, 1);
                if (face != null && stride == TANGENT_STRIDE) {
                    data.position(output + STRIDE);
                    vector(data, packed(face.tangent().x()), packed(face.tangent().y()), packed(face.tangent().z()), face.tangent().w());
                }
                data.position(output + stride);
            }
        }
        return data.array();
    }

    /**
     * MeshData.sortQuads with VertexSorting.DISTANCE_TO_ORIGIN: each quad centre is the midpoint of its first and
     * third vertex, and quads are ordered by descending squared distance from the origin with a stable sort. The distance
     * is the game's own call, since its rounding decides between quads that are almost equally far.
     */
    static ByteBuffer sortedBackToFront(ByteBuffer source, int stride) {
        int quadBytes = stride * 4;
        if (source.remaining() % quadBytes != 0) throw new IllegalArgumentException("Translucent entity geometry is not quad aligned");
        int quads = source.remaining() / quadBytes, base = source.position();
        var distance = new float[quads];
        var centre = new org.joml.Vector3f();
        for (int q = 0; q < quads; q++) {
            int v0 = base + q * quadBytes, v2 = v0 + 2 * stride;
            distance[q] = centre.set((source.getFloat(v0) + source.getFloat(v2)) / 2f, (source.getFloat(v0 + 4) + source.getFloat(v2 + 4)) / 2f,
                    (source.getFloat(v0 + 8) + source.getFloat(v2 + 8)) / 2f).distanceSquared(0, 0, 0);
        }
        var order = new long[quads];
        for (int q = 0; q < quads; q++) order[q] = dev.unifiedrenderer.integration.entities.QuadOrder.key(distance[q], q);
        java.util.Arrays.sort(order);
        var sorted = ByteBuffer.allocate(source.remaining()).order(ByteOrder.LITTLE_ENDIAN);
        for (long q : order) sorted.put(sorted.position(), source, base + (int) q * quadBytes, quadBytes).position(sorted.position() + quadBytes);
        return sorted.flip();
    }

    /**
     * @param glyph Iris's GLYPH layout for world text: the lightmap coordinates, the quad's face normal packed to
     *              signed bytes (NormalHelper.computeFaceNormal) and the no-overlay coordinates (0, 10).
     * @param packedLight the text's own light. See-through text has no lightmap attribute in the game, but Iris's GLYPH
     *              format keeps the one its glyphs submit.
     */
    static byte[] specialGeometry(ByteBuffer source, VertexFormat format, int outputStride, boolean glyph, int packedLight) {
        int stride = format.getVertexSize();
        var position = format.getElement("Position");
        var uv = format.equals(DefaultVertexFormat.POSITION_COLOR) ? null : format.getElement("UV0");
        var tint = format.getElement("Color");
        var light = glyph ? format.getElement("UV2") : null;
        if (position == null || !position.format().name().equals("RGB32_FLOAT")
                || uv != null && !uv.format().name().equals("RG32_FLOAT") || tint != null && !tint.format().name().equals("RGBA8_UNORM")
                || source.remaining() == 0 || source.remaining() % (stride * 4) != 0)
            throw new IllegalArgumentException("Invalid live textured special-feature vertex layout");
        var data = ByteBuffer.allocate(source.remaining() / stride * outputStride).order(ByteOrder.LITTLE_ENDIAN);
        for (int start = source.position(); start < source.limit(); start += stride) {
            int output = data.position();
            int p = start + position.offset(), c = tint == null ? 0 : start + tint.offset();
            vector(data, source.getFloat(p), source.getFloat(p + 4), source.getFloat(p + 8), 1);
            if (uv == null) vector(data, 0, 0, 0, 1);
            else vector(data, source.getFloat(start + uv.offset()), source.getFloat(start + uv.offset() + 4), 0, 1);
            // Text carries its lightmap coordinates; Iris gives full light to formats without any.
            if (!glyph) vector(data, FULL_LIGHT, FULL_LIGHT, 0, 1);
            else {
                if (light == null) vector(data, packedLight & 0xffff, packedLight >>> 16, 0, 1);
                else vector(data, source.getShort(start + light.offset()), source.getShort(start + light.offset() + 2), 0, 1);
            }
            data.position(output + COLOR);
            // A format without color (the water mask) takes Iris's default white vertex color.
            if (tint == null) vector(data, 1, 1, 1, 1);
            else vector(data, color(source, c), color(source, c + 1), color(source, c + 2), color(source, c + 3));
            if (glyph) {
                int quad = start - (start - source.position()) / stride % 4 * stride, p0 = quad + position.offset();
                float dx0 = source.getFloat(p0 + 2 * stride) - source.getFloat(p0), dy0 = source.getFloat(p0 + 2 * stride + 4) - source.getFloat(p0 + 4),
                        dz0 = source.getFloat(p0 + 2 * stride + 8) - source.getFloat(p0 + 8);
                float dx1 = source.getFloat(p0 + 3 * stride) - source.getFloat(p0 + stride),
                        dy1 = source.getFloat(p0 + 3 * stride + 4) - source.getFloat(p0 + stride + 4),
                        dz1 = source.getFloat(p0 + 3 * stride + 8) - source.getFloat(p0 + stride + 8);
                float nx = dy0 * dz1 - dz0 * dy1, ny = dz0 * dx1 - dx0 * dz1, nz = dx0 * dy1 - dy0 * dx1;
                float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
                if (length > 0) { nx /= length; ny /= length; nz /= length; }
                data.putFloat((int) (nx * 127) / 127f).putFloat((int) (ny * 127) / 127f).putFloat((int) (nz * 127) / 127f);
                data.position(output + OVERLAY);
                data.putInt(0).putInt(10);
            }
            data.position(output + outputStride);
        }
        return data.array();
    }

    private static final float FULL_LIGHT = 240;

    private static void vertex(ByteBuffer data, ByteBuffer source, int position, float u, float v, float blockLight, float skyLight,
                               float r, float g, float b, float a, float nx, float ny, float nz) {
        int output = data.position();
        vector(data, source.getFloat(position), source.getFloat(position + 4), source.getFloat(position + 8), 1);
        vector(data, u, v, 0, 1);
        vector(data, blockLight, skyLight, 0, 1);
        vector(data, r, g, b, a);
        data.putFloat(nx).putFloat(ny).putFloat(nz);
        data.position(output + OVERLAY);
        data.putInt(0).putInt(10);
    }

    /** Both ends of each line twice, as the game stores them; the normal is the direction. */
    static byte[] lines(ByteBuffer source, VertexFormat format, int outputStride) {
        int stride = format.getVertexSize(), position = format.getElement("Position").offset(), tint = format.getElement("Color").offset(),
                normal = format.getElement("Normal").offset();
        if (source.remaining() == 0 || source.remaining() % (stride * 4) != 0) throw new IllegalArgumentException("Invalid live line layout");
        var data = ByteBuffer.allocate(source.remaining() / stride * outputStride).order(ByteOrder.LITTLE_ENDIAN);
        for (int p = source.position(); p < source.limit(); p += stride) {
            int output = data.position();
            vertex(data, source, p + position, 0, 0, FULL_LIGHT, FULL_LIGHT, color(source, p + tint), color(source, p + tint + 1), color(source, p + tint + 2),
                    color(source, p + tint + 3), signed(source, p + normal), signed(source, p + normal + 1), signed(source, p + normal + 2));
            data.position(output + outputStride);
        }
        return data.array();
    }

    /** @param packedLight for a format without its own */
    static byte[] plates(ByteBuffer source, VertexFormat format, int outputStride, int packedLight) {
        int stride = format.getVertexSize(), position = format.getElement("Position").offset(), tint = format.getElement("Color").offset();
        var light = format.contains("UV2") ? format.getElement("UV2") : null;
        if (source.remaining() == 0 || source.remaining() % (stride * 4) != 0) throw new IllegalArgumentException("Invalid live plate layout");
        var data = ByteBuffer.allocate(source.remaining() / stride * outputStride).order(ByteOrder.LITTLE_ENDIAN);
        for (int p = source.position(); p < source.limit(); p += stride) {
            int output = data.position();
            vertex(data, source, p + position, 0.5f, 0.5f, light == null ? packedLight & 0xffff : source.getShort(p + light.offset()),
                    light == null ? packedLight >>> 16 : source.getShort(p + light.offset() + 2), color(source, p + tint), color(source, p + tint + 1),
                    color(source, p + tint + 2), color(source, p + tint + 3), 0, 0, 1);
            data.position(output + outputStride);
        }
        return data.array();
    }

    /** Triangles as quads whose last corner repeats. */
    static ByteBuffer quads(ByteBuffer triangles, int stride) {
        int face = stride * 3;
        if (triangles.remaining() % face != 0) throw new IllegalArgumentException("Invalid live triangle layout");
        var data = ByteBuffer.allocate(triangles.remaining() / 3 * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (int p = triangles.position(); p < triangles.limit(); p += face)
            data.put(triangles.duplicate().position(p).limit(p + face)).put(triangles.duplicate().position(p + 2 * stride).limit(p + face));
        return data.flip();
    }

    /** A triangle strip as quads whose last corner repeats, so that each triangle keeps its first vertex and with it its color. */
    static byte[] strip(ByteBuffer source, VertexFormat format, int outputStride) {
        int stride = format.getVertexSize(), position = format.getElement("Position").offset(), tint = format.getElement("Color").offset(),
                light = format.getElement("UV2").offset(), triangles = source.remaining() / stride - 2;
        if (triangles < 1 || source.remaining() % stride != 0) throw new IllegalArgumentException("Invalid live strip layout");
        var data = ByteBuffer.allocate(triangles * 4 * outputStride).order(ByteOrder.LITTLE_ENDIAN);
        for (int triangle = 0; triangle < triangles; triangle++) for (int corner = 0; corner < 4; corner++) {
            int odd = triangle & 1, index = triangle + switch (corner) { case 0 -> 0; case 1 -> 1 + odd; default -> 2 - odd; };
            int p = source.position() + index * stride;
            int output = data.position();
            vertex(data, source, p + position, 0, 0, source.getShort(p + light), source.getShort(p + light + 2), color(source, p + tint),
                    color(source, p + tint + 1), color(source, p + tint + 2), color(source, p + tint + 3), 0, 0, 1);
            data.position(output + outputStride);
        }
        return data.array();
    }

    /** The faces of a portal as Iris submits them: a dark tint, full light and a fifth of the texture that drifts with time. */
    static byte[] portal(ByteBuffer source, VertexFormat format, int outputStride, float time) {
        int stride = format.getVertexSize(), position = format.getElement("Position").offset();
        if (source.remaining() == 0 || source.remaining() % (stride * 4) != 0) throw new IllegalArgumentException("Invalid live portal layout");
        var data = ByteBuffer.allocate(source.remaining() / stride * outputStride).order(ByteOrder.LITTLE_ENDIAN);
        float drift = time * 0.01f % 1f;
        for (int quad = source.position(); quad < source.limit(); quad += stride * 4) {
            int a = quad + position, b = a + stride, c = b + stride;
            float ux = source.getFloat(b) - source.getFloat(a), uy = source.getFloat(b + 4) - source.getFloat(a + 4), uz = source.getFloat(b + 8) - source.getFloat(a + 8);
            float vx = source.getFloat(c) - source.getFloat(a), vy = source.getFloat(c + 4) - source.getFloat(a + 4), vz = source.getFloat(c + 8) - source.getFloat(a + 8);
            float nx = uy * vz - uz * vy, ny = uz * vx - ux * vz, nz = ux * vy - uy * vx;
            float length = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            if (length > 0) { nx /= length; ny /= length; nz /= length; }
            for (int corner = 0; corner < 4; corner++) {
                int output = data.position();
                vertex(data, source, a + corner * stride, drift + (corner >= 2 ? 0.2f : 0), drift + (corner == 1 || corner == 2 ? 0.2f : 0),
                        FULL_LIGHT, FULL_LIGHT, color(0.075f), color(0.15f), color(0.2f), 1, packed(nx), packed(ny), packed(nz));
                data.position(output + MATERIAL);
                vector(data, 0, 0, 0, 1);
                vector(data, 0, 0, 0, 1);
                vector(data, drift + 0.1f, drift + 0.1f, 0, 1);
                data.position(output + outputStride);
            }
        }
        return data.array();
    }

    /** What the eight bits of a vertex color keep. */
    private static float color(float component) { return (int) (component * 255) / 255f; }

    private static float signed(ByteBuffer source, int offset) { return Math.max(-1f, source.get(offset) / 127f); }

    private static float color(ByteBuffer source, int offset) { return Byte.toUnsignedInt(source.get(offset)) / 255f; }

    private static void vector(ByteBuffer destination, float x, float y, float z, float w) {
        destination.putFloat(x).putFloat(y).putFloat(z).putFloat(w);
    }

    private static float packed(float component) { return (int) (component * 127) / 127f; }
}
