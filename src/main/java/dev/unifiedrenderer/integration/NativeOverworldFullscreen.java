package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.shader.runtime.TracedReflections;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.SpirvReflection;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule.ColorSide;
import dev.unifiedrenderer.shader.runtime.PackFullscreenProgram;
import dev.unifiedrenderer.shader.runtime.PackRuntimePlan;
import dev.unifiedrenderer.shader.runtime.PackInputRules.Group;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.lwjgl.vulkan.VK10.*;

/** A prepare, deferred, composite or final pass of the pack. Its place in the schedule says what it reads, writes and needs mips of. */
final class NativeOverworldFullscreen implements AutoCloseable, Destroyable {
    private record Mips(VulkanGpuTexture image, NativeOddColorMips odd) {}
    private record Readback(String name, int frameIndex, VulkanGpuBuffer buffer) {}

    private final String name;
    private final com.mojang.renderpearl.api.device.GpuDevice frontend = RenderSystem.getDevice();
    private final com.mojang.renderpearl.backend.vulkan.VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final org.lwjgl.vulkan.VkDevice device = backend.vkDevice();
    private final SettledPipeline pipeline;
    private final PackFullscreenProgram.Compiled program;
    private final NativeGraphicsBindings.Plan bindings;
    private final NativePackInputs.Bound inputs;
    private final List<VulkanGpuTextureView> outputs;
    private final List<Mips> mips = new ArrayList<>();
    private final int width, height;
    private final PackRuntimePlan.Area area;
    private final VulkanGpuBuffer vertices, indices;
    private final FrameObserver observer;
    private final List<Readback> readbacks = new ArrayList<>();
    private final List<Map<String, Object>> completedReadbacks = new ArrayList<>();
    private long coveragePool;
    private int coverageQueries, frameIndex;
    private boolean closed, destroyed;

    NativeOverworldFullscreen(String name, NativeOverworldTargets targets, NativePackInputs shared, PackFullscreenProgram.Compiled program,
                              NativeGraphicsBindings.Limits limits, FrameObserver observer) throws IOException {
        this.name = name;
        this.program = program;
        this.observer = observer;
        var stage = targets.stage(name);
        bindings = NativeGraphicsBindings.compile(program.contract(), program.vertex().usage(), program.fragment().usage(), limits, UniformLayout.OPTIMIZED_SUBSET);
        var routes = program.contract().outputs();
        NativeGraphicsBindings.validateColorAttachmentCount(bindings, routes.size());
        List<ColorSide> written = stage.writesFinal() ? List.of() : routes.stream().map(route -> stage.writes().stream()
                .filter(side -> side.target() == route.packAttachment()).findFirst().orElseThrow()).toList();
        // A pass that only writes custom images still rasterizes over the target of the schedule.
        outputs = stage.writesFinal() ? List.of(targets.finalView()) : (written.isEmpty() ? stage.writes() : written).stream().map(targets::view).toList();
        width = outputs.getFirst().getWidth(0);
        height = outputs.getFirst().getHeight(0);
        area = stage.viewport().on(width, height);
        inputs = shared.bind(name, stage, Group.of(name), bindings, program.contract(), Set.of(), written, false);
        for (var side : stage.mipSources()) {
            var odd = new NativeOddColorMips();
            var image = (VulkanGpuTexture) targets.chain(side).texture();
            mips.add(new Mips(image, odd));
            odd.prepare(image, observer.root(), "persistent-" + name + (mips.size() == 1 ? "" : "-" + side.id()));
        }
        var quad = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN);
        for (int[] corner : new int[][]{{0, 0}, {1, 0}, {1, 1}, {0, 1}})
            quad.putFloat(corner[0]).putFloat(corner[1]).putFloat(0).putFloat(corner[0]).putFloat(corner[1]);
        vertices = upload(name + " fullscreen vertices", GpuBuffer.USAGE_VERTEX, quad.array());
        indices = upload(name + " fullscreen indices", GpuBuffer.USAGE_INDEX, QuadIndices.single());
        pipeline = createPipeline();
    }

    String name() { return name; }
    /** Whether the first draw would not wait for the driver. */
    boolean ready() { return pipeline.ready(); }

    /** @param structure what reflections search, or 0; {@code structureOffset} leads there from the camera's block
     *  @return what a capture notes about the draw */
    Map<String, Object> record(FrameMemory memory, Map<String, UniformBlockWriter.Value> values, long structure, int[] structureOffset) {
        var uniforms = LiveFrameUniforms.encode(bindings.requiredUniforms(), name, member -> switch (member) {
            case "urTranslator_modelViewProjection" -> fullscreenTransform();
            case "urTranslator_viewportHeight" -> UniformBlockWriter.floats(height);
            case TracedReflections.STRUCTURE -> UniformBlockWriter.ints((int) structure, (int) (structure >>> 32));
            case TracedReflections.OFFSET -> UniformBlockWriter.ints(structureOffset);
            case "aspectRatio" -> UniformBlockWriter.floats((float) width / height);
            default -> null;
        }, values);
        var scope = new LinkedHashMap<>(inputs.resources());
        scope.put(bindings.requiredUniforms().name(), memory.uniform(uniforms).uniform());
        var descriptors = memory.descriptors(bindings, scope);
        var graphics = pipeline.select(uniforms);
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            // The barriers cover the custom images and buffers too: all of them stay in one layout.
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            for (var chain : mips) NativeColorMips.record(commands, chain.image(), chain.odd());
            inputs.copy(commands, stack);
            if (coveragePool != 0) {
                if (frameIndex >= coverageQueries) throw new IllegalStateException("Fullscreen coverage query range exceeded");
                vkCmdResetQueryPool(commands, coveragePool, frameIndex, 1);
            }
            GraphicsPipelines.recordFullscreenDraw(commands, graphics, descriptors, vertices, indices, outputs, width, height, area, coveragePool, frameIndex);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not record " + name);
            encoder.execute(commands);
        }
        if (observer.enabled()) capture();
        frameIndex++;
        return observer.enabled() ? Map.of("outputs", outputs.stream().map(view -> id((VulkanGpuTexture) view.texture())).toList(),
                "viewport", List.of(width, height), "uniformSha256", observer.hash(uniforms)) : Map.of();
    }

    private void capture() {
        for (int i = 0; i < outputs.size(); i++)
            if (observer.intermediates() || name.equals("final")) capture((VulkanGpuTexture) outputs.get(i).texture(), "output-" + i);
        if (!observer.intermediates()) return;
        inputs.resources().forEach((sampler, resource) -> {
            if (resource instanceof NativeGraphicsDescriptors.ImageResource image && image.lifetimeAnchor() instanceof VulkanGpuTextureView view
                    && (sampler.startsWith("colortex") || sampler.startsWith("depthtex")))
                capture((VulkanGpuTexture) view.texture(), "sampled-" + sampler);
        });
    }

    private void capture(VulkanGpuTexture texture, String label) {
        var buffer = observer.buffers.acquire((long) texture.getWidth(0) * texture.getHeight(0) * texture.getFormat().blockSize());
        readbacks.add(new Readback(label, frameIndex, buffer));
        Gpu.copy(frontend.createCommandEncoder(), texture, buffer, 0, () -> {}, 0);
    }

    /** Counts the samples of the first {@code frames} frames, to prove that the draw covers the image. */
    void enableCoverageProof(int frames) {
        if (coveragePool != 0 || frames <= 0 || frameIndex != 0) throw new IllegalStateException("Invalid fullscreen coverage query configuration");
        try (var stack = MemoryStack.stackPush()) {
            var handle = stack.mallocLong(1);
            var info = VkQueryPoolCreateInfo.calloc(stack).sType$Default().queryType(VK_QUERY_TYPE_OCCLUSION).queryCount(frames);
            if (vkCreateQueryPool(device, info, null, handle) != VK_SUCCESS) throw new IllegalStateException("Could not count the samples of " + name);
            coveragePool = handle.get(0);
            coverageQueries = frames;
        }
    }

    List<Long> readCoverageProof() {
        if (coveragePool == 0 || frameIndex != coverageQueries) throw new IllegalStateException("Incomplete fullscreen coverage query sequence");
        try (var stack = MemoryStack.stackPush()) {
            var samples = stack.mallocLong(frameIndex);
            int result = vkGetQueryPoolResults(device, coveragePool, 0, frameIndex, samples, Long.BYTES, VK_QUERY_RESULT_64_BIT);
            if (result != VK_SUCCESS) throw new IllegalStateException("Could not read the samples of " + name + ": " + result);
            var counts = new ArrayList<Long>(frameIndex);
            while (samples.hasRemaining()) counts.add(samples.get());
            return List.copyOf(counts);
        }
    }

    private SettledPipeline createPipeline() {
        var active = program.vertex().usage().active().stream().map(resource -> resource.declaration())
                .filter(resource -> resource.kind() == SpirvReflection.Kind.INPUT).map(SpirvReflection.Resource::location).toList();
        var attributes = program.contract().attributes().stream().filter(value -> active.contains(value.location())).map(value -> switch (value.name()) {
            case "urTranslator_vertex" -> new GraphicsPipelines.Attribute(value.location(), VK_FORMAT_R32G32B32_SFLOAT, 0);
            case "urTranslator_texCoord0" -> new GraphicsPipelines.Attribute(value.location(), VK_FORMAT_R32G32_SFLOAT, 12);
            default -> throw new IllegalArgumentException("Unexpected " + name + " vertex input " + value.name());
        }).toList();
        var formats = outputs.stream().mapToInt(view -> VulkanConst.toVk(view.texture().getFormat())).toArray();
        return new SettledPipeline(name, device, encoder, bindings, program.fragment().module().spirv(),
                (graphics, layout) -> GraphicsPipelines.createFullscreenPipeline(device, graphics, program.vertex(), program.fragment(), layout, 20,
                        attributes, formats));
    }

    private VulkanGpuBuffer upload(String label, int usage, byte[] bytes) {
        var buffer = (VulkanGpuBuffer) frontend.createBuffer(() -> label, usage | GpuBuffer.USAGE_MAP_WRITE, bytes.length);
        try {
            try (var mapping = buffer.map(false, true)) { mapping.data().put(bytes); }
            return buffer;
        } catch (RuntimeException | LinkageError failure) {
            buffer.close();
            throw failure;
        }
    }

    static String id(VulkanGpuTexture texture) { return Long.toUnsignedString(texture.vkImage(), 16); }

    void drainProof(int completedFrame) throws IOException {
        for (var iterator = readbacks.iterator(); iterator.hasNext();) {
            var read = iterator.next();
            if (read.frameIndex() > completedFrame) break;
            String file = "persistent-" + name + "-" + read.name() + "-" + read.frameIndex() + ".bin";
            // The image gate compares finished images top-down.
            String hash = observer.export(read.buffer(), file, name.equals("final") && read.name().startsWith("output-") ? width * Integer.BYTES : 0);
            completedReadbacks.add(Map.of("file", file, "bytes", read.buffer().size(), "sha256", hash));
            observer.buffers.exported(read.buffer());
            iterator.remove();
        }
    }

    List<Map<String, Object>> writeProof() throws IOException {
        drainProof(Integer.MAX_VALUE);
        return List.copyOf(completedReadbacks);
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        encoder.queueForDestroy(this);
        indices.close();
        vertices.close();
        readbacks.clear(); // The observer owns pending and exported buffers.
    }

    @Override public void destroy() {
        if (coveragePool != 0) vkDestroyQueryPool(device, coveragePool, null);
        mips.forEach(chain -> chain.odd().destroy());
        if (pipeline != null) pipeline.destroy();
        // Closing the views of the mips can enqueue further native destruction.
        encoder.queueForDestroy(() -> destroyed = true);
    }

    boolean destroyed() { return destroyed; }

    /** Iris draws these passes with a quad from 0 to 1, which this brings into clip space. */
    static UniformBlockWriter.FloatValue fullscreenTransform() {
        return UniformBlockWriter.floats(2, 0, 0, 0, 0, 2, 0, 0, 0, 0, 0, 0, -1, -1, 0, 1);
    }
}
