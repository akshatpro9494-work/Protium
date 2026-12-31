package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Models;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import dev.unifiedrenderer.compiler.SpirvReflection;
import dev.unifiedrenderer.integration.scene.FeatureRoutes;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkFormatProperties;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.VK10.*;

/**
 * Draws models from the vertices that the game has already put on the GPU. The GPU turns the game's bytes and shorts into what
 * pack programs read, with the values of {@link FeatureGeometry#geometry}. What the game's format lacks is the same for the whole
 * draw, or for each quad.
 */
public final class GameModelVertices {
    /** One element for all vertices, and one for each vertex. Binding 2 holds the rows of terrain. */
    private static final int CONSTANTS = 1;
    static final int MIDDLES = 3, MIDDLE_STRIDE = 2 * Float.BYTES;
    private static final int CONSTANT_BYTES = 8 * Float.BYTES;
    private static final boolean ENABLED = !"false".equals(System.getProperty("unifiedrenderer.gameModelVertices"));
    private static Boolean supported;
    private static boolean use = ENABLED;

    /** @param middles whether the program reads the middle of a quad's texture */
    record Layout(int stride, List<GraphicsPipelines.Attribute> attributes, boolean middles) {}

    /** The vertices of one draw. */
    record Placed(long vertices, long offset, FrameMemory.Slice constants, FrameMemory.Slice middles, int indices) {
        void bind(VkCommandBuffer commands, MemoryStack stack) {
            try (var frame = stack.push()) {
                vkCmdBindVertexBuffers(commands, 0, frame.longs(vertices, constants.handle()), frame.longs(offset, constants.offset()));
                if (middles != null) vkCmdBindVertexBuffers(commands, MIDDLES, frame.longs(middles.handle()), frame.longs(middles.offset()));
            }
        }
    }

    private GameModelVertices() {}

    /** For tests that compare. Without it each submission is a draw of its own. */
    public static void use(boolean game) { use = ENABLED && game; }

    static boolean active() { return use; }

    /** @return null for a pipeline whose vertices {@link FeatureGeometry} must turn into others */
    static Layout layout(RenderPipeline source, PackPrepareProgram.Stage vertex) {
        var route = FeatureRoutes.route(source);
        if (!use || route == null || route.shape() != FeatureRoutes.Shape.MODEL || FeatureGeometry.readsTangent(vertex) || !supported()) return null;
        var format = source.getVertexFormatBinding(0);
        if (!Models.entity(format)) return null;
        int normal = format.getElement("Normal").offset();
        boolean middles = false;
        var attributes = new ArrayList<GraphicsPipelines.Attribute>();
        for (var input : vertex.usage().active()) {
            var declaration = input.declaration();
            if (declaration.kind() != SpirvReflection.Kind.INPUT) continue;
            int location = declaration.location();
            var row = ResidentTerrain.instanceAttribute(declaration.name(), location);
            // What a format leaves out is 0, 0, 0, 1.
            attributes.add(row != null ? row : switch (declaration.name()) {
                case "urTranslator_vertex" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32B32_SFLOAT, 0);
                case "urTranslator_color" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R8G8B8A8_UNORM, 12);
                case "urTranslator_texCoord0" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32_SFLOAT, 16);
                case "urEntityOverlayUv" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R16G16_SINT, 24);
                case "urTranslator_texCoord1" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R16G16_SSCALED, 28);
                case "urTranslator_normal" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R8G8B8A8_SNORM, normal);
                case "mc_Entity" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32B32A32_SFLOAT, 0, CONSTANTS);
                case "at_midBlock" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32B32A32_SFLOAT, 16, CONSTANTS);
                case "mc_midTexCoord" -> new GraphicsPipelines.Attribute(location, VK_FORMAT_R32G32_SFLOAT, 0, MIDDLES);
                default -> throw new IllegalStateException("Unknown feature vertex input " + declaration.name());
            });
            middles |= declaration.name().equals("mc_midTexCoord");
        }
        return new Layout(format.getVertexSize(), List.copyOf(attributes), middles);
    }

    private static boolean supported() {
        if (supported == null) try (var stack = MemoryStack.stackPush()) {
            var device = RendererDiagnostics.borrowedVulkanDevice().vkDevice().getPhysicalDevice();
            var properties = VkFormatProperties.calloc(stack);
            boolean all = true;
            for (int format : new int[]{VK_FORMAT_R16G16_SSCALED, VK_FORMAT_R16G16_SINT, VK_FORMAT_R8G8B8A8_SNORM, VK_FORMAT_R8G8B8A8_UNORM}) {
                vkGetPhysicalDeviceFormatProperties(device, format, properties);
                all &= (properties.bufferFeatures() & VK_FORMAT_FEATURE_VERTEX_BUFFER_BIT) != 0;
            }
            supported = all;
        }
        return supported;
    }

    /**
     * @param sources draws that {@link GameFeatureInputs.FeatureDraw#joins} each other
     * @param sorted  whether quads that the game sorts are drawn in that order
     * @param ids     null for those the scene has
     */
    static Placed place(FrameMemory memory, List<GameFeatureInputs.FeatureDraw> sources, Layout layout, boolean sorted, FeatureGeometry.Ids ids) {
        var first = sources.getFirst();
        sorted &= first.sorted();
        // The parts of a draw lie one after another where the game wrote them, unless another submission is between them.
        boolean placed = !sorted && first.uploaded() != null;
        long bytes = 0;
        for (var source : sources) {
            placed &= source.uploaded() == first.uploaded() && source.stageVertexOffset() == first.stageVertexOffset() + bytes;
            bytes += source.vertices().remaining();
        }
        var parts = new ByteBuffer[sorted || !placed || layout.middles() ? sources.size() : 0];
        for (int i = 0; i < parts.length; i++)
            parts[i] = sorted ? FeatureGeometry.sortedBackToFront(sources.get(i).vertices(), layout.stride()) : sources.get(i).vertices();
        long buffer = placed ? first.uploaded().vkBuffer() : 0, offset = first.stageVertexOffset();
        if (!placed) {
            var slice = memory.allocate(bytes, 16);
            var data = memory.data(slice);
            for (var part : parts) data.put(part.duplicate());
            buffer = slice.handle();
            offset = slice.offset();
        }
        int vertices = Math.toIntExact(bytes / layout.stride());
        FrameMemory.Slice middles = null;
        if (layout.middles()) {
            middles = memory.allocate((long) vertices * MIDDLE_STRIDE, 16);
            long to = MemoryUtil.memAddress(memory.data(middles));
            for (var part : parts) to = middles(part, layout.stride(), to);
        }
        var constants = memory.allocate(CONSTANT_BYTES, 16);
        memory.data(constants).putFloat(ids == null ? 0 : ids.entity()).putFloat(ids == null ? 0 : ids.block()).putFloat(ids == null ? 0 : ids.item()).putFloat(1)
                .putFloat(0).putFloat(0).putFloat(0).putFloat(1);
        return new Placed(buffer, offset, constants, middles, vertices / 4 * 6);
    }

    /** The middle of each quad's texture, for all four corners. @return the address after the last */
    static long middles(ByteBuffer source, int stride, long to) {
        for (int quad = source.position(); quad < source.limit(); quad += stride * 4) {
            float u = 0, v = 0;
            for (int p = quad; p < quad + stride * 4; p += stride) {
                u += source.getFloat(p + 16);
                v += source.getFloat(p + 20);
            }
            long middle = Float.floatToRawIntBits(u * 0.25f) & 0xffffffffL | (long) Float.floatToRawIntBits(v * 0.25f) << 32;
            for (int corner = 0; corner < 4; corner++, to += MIDDLE_STRIDE) MemoryUtil.memPutLong(to, middle);
        }
        return to;
    }
}
