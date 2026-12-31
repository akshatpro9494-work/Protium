package dev.unifiedrenderer.integration.plain;

import dev.unifiedrenderer.game.Terrain;
import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.blaze3d.pipeline.RenderPipeline;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import dev.unifiedrenderer.integration.FarthestDepths;
import dev.unifiedrenderer.integration.PipelineStore;
import dev.unifiedrenderer.integration.RendererDiagnostics;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.lwjgl.vulkan.EXTMeshShader.*;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdBeginRenderingKHR;
import static org.lwjgl.vulkan.KHRDynamicRendering.vkCmdEndRenderingKHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Draws the solid and cutout terrain of a frame in clusters and leaves out those behind something, just before the game's main
 * pass. What was seen in the last frame comes first, then what the depths of that show to be visible, so nothing is missing.
 * Shaders and pipelines are made in the background; until they are ready the usual draws stay.
 */
final class PlainMeshes implements Destroyable {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    private static final int STAGES = VK_SHADER_STAGE_TASK_BIT_EXT | VK_SHADER_STAGE_MESH_BIT_EXT;
    private static final List<RenderPipeline> GAME = Terrain.opaque();

    /** Draws of one layer that share a vertex buffer: their first command and how many. */
    record Draw(VulkanGpuBuffer quads, int first, int count) {}
    /** @param layers the draws of solid and of cutout terrain */
    record Frame(List<List<Draw>> layers, GpuBufferSlice rows, GpuBufferSlice commands, GpuBufferSlice transform, GpuTextureView atlas) {}

    private final VkDevice device = RendererDiagnostics.borrowedVulkanDevice().vkDevice();
    private final VulkanCommandEncoder encoder = RendererDiagnostics.borrowedVulkanDevice().createCommandEncoder();
    private final long[] pipelines = new long[GAME.size()];
    private long set, layout;
    private FarthestDepths depths;
    private int frames;
    /** False once done when the shaders are not known. */
    private final CompletableFuture<Boolean> made;

    PlainMeshes(PlainMeshShader.Sources sources) {
        made = CompletableFuture.supplyAsync(() -> {
            try { return make(sources); }
            catch (RuntimeException failure) {
                LOGGER.warn("Hidden terrain is drawn as well, its shaders could not be made", failure);
                return false;
            }
        });
    }

    /** Whether a frame of this target can be drawn from here. On the render thread. */
    boolean ready(RenderTarget target) {
        if (!made.isDone() || !made.join()) return false;
        if (depths == null || depths.width != target.width || depths.height != target.height) {
            drop(depths);
            depths = new FarthestDepths(device, target.width, target.height);
        }
        return true;
    }

    private void drop(FarthestDepths old) {
        if (old == null) return;
        old.close();
        encoder.queueForDestroy(old::destroy);
    }

    void record(Frame frame, RenderTarget target, GpuSampler sampler, GpuTextureView lightmap) {
        var color = (VulkanGpuTextureView) target.getColorTextureView();
        var depth = (VulkanGpuTextureView) target.getDepthTextureView();
        frames++;
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            var colors = VkRenderingAttachmentInfoKHR.calloc(1, stack);
            attachment(colors.get(0), color);
            var depthInfo = VkRenderingAttachmentInfoKHR.calloc(stack);
            attachment(depthInfo, depth);
            var info = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1).pColorAttachments(colors).pDepthAttachment(depthInfo);
            info.renderArea().extent().set(target.width, target.height);
            var viewport = VkViewport.calloc(1, stack);
            viewport.get(0).width(target.width).height(target.height).maxDepth(1);
            var scissor = VkRect2D.calloc(1, stack);
            scissor.get(0).extent().set(target.width, target.height);
            vkCmdSetViewport(commands, 0, viewport);
            vkCmdSetScissor(commands, 0, scissor);
            var writes = resources(stack, frame, sampler, lightmap);

            vkCmdBeginRenderingKHR(commands, info);
            draw(commands, stack, writes, frame, 0, TerrainMeshShader.SEEN_BEFORE);
            vkCmdEndRenderingKHR(commands);
            depths.reduce(commands, depth);
            vkCmdBeginRenderingKHR(commands, info);
            draw(commands, stack, writes, frame, 0, TerrainMeshShader.NEWLY_SEEN);
            draw(commands, stack, writes, frame, 1, TerrainMeshShader.SEEN);
            vkCmdEndRenderingKHR(commands);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            check(vkEndCommandBuffer(commands));
        }
        encoder.execute(commands);
    }

    private void draw(VkCommandBuffer commands, MemoryStack stack, VkWriteDescriptorSet.Buffer writes, Frame frame, int layer, int mode) {
        var draws = frame.layers.get(layer);
        if (draws.isEmpty()) return;
        vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelines[layer]);
        for (var draw : draws) {
            writes.get(PlainMeshShader.QUADS).pBufferInfo().get(0).buffer(draw.quads.vkBuffer()).offset(0).range(draw.quads.size());
            vkCmdPushDescriptorSetKHR(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, writes);
            // A place in the boxes tells the frame in 15 bits.
            vkCmdPushConstants(commands, layout, STAGES, 0, stack.ints(draw.first, mode, frames & 32767, frames - 1 & 32767, depths.width, depths.height));
            vkCmdDrawMeshTasksEXT(commands, draw.count, 1, 1);
        }
    }

    private VkWriteDescriptorSet.Buffer resources(MemoryStack stack, Frame frame, GpuSampler sampler, GpuTextureView lightmap) {
        var writes = VkWriteDescriptorSet.calloc(PlainMeshShader.BINDINGS, stack);
        // In the order of PlainMeshShader.UNIFORMS; the terrain pages follow with each draw.
        buffer(writes, stack, 0, RenderSystem.getProjectionMatrixBuffer());
        buffer(writes, stack, 1, RenderSystem.getShaderFog());
        buffer(writes, stack, 2, RenderSystem.getGlobalSettingsUniform().slice());
        buffer(writes, stack, 3, frame.transform);
        texture(writes, stack, 4, frame.atlas, sampler);
        texture(writes, stack, 5, lightmap, RenderSystem.getSamplerCache().getClampToEdge(FilterMode.LINEAR));
        buffer(writes, stack, PlainMeshShader.QUADS, depths.buffer().slice());
        buffer(writes, stack, PlainMeshShader.ROWS, frame.rows);
        buffer(writes, stack, PlainMeshShader.COMMANDS, frame.commands);
        buffer(writes, stack, PlainMeshShader.FARTHEST, depths.buffer().slice());
        return writes;
    }

    private static int type(int binding) {
        return binding >= PlainMeshShader.QUADS ? VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
                : binding >= PlainMeshShader.FIRST_TEXTURE ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER;
    }

    private static void buffer(VkWriteDescriptorSet.Buffer writes, MemoryStack stack, int binding, GpuBufferSlice slice) {
        var info = VkDescriptorBufferInfo.calloc(1, stack);
        info.get(0).buffer(((VulkanGpuBuffer) slice.buffer()).vkBuffer()).offset(slice.offset()).range(slice.length());
        writes.get(binding).sType$Default().dstBinding(binding).descriptorCount(1).descriptorType(type(binding)).pBufferInfo(info);
    }

    private static void texture(VkWriteDescriptorSet.Buffer writes, MemoryStack stack, int binding, GpuTextureView view, GpuSampler sampler) {
        var info = VkDescriptorImageInfo.calloc(1, stack);
        info.get(0).sampler(((VulkanGpuSampler) sampler).vkSampler()).imageView(((VulkanGpuTextureView) view).vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
        writes.get(binding).sType$Default().dstBinding(binding).descriptorCount(1).descriptorType(type(binding)).pImageInfo(info);
    }

    private static void attachment(VkRenderingAttachmentInfo info, VulkanGpuTextureView view) {
        info.sType$Default().imageView(view.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL).loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE);
    }

    private boolean make(PlainMeshShader.Sources sources) {
        byte[] task;
        var programs = new PlainMeshShader.Programs[GAME.size()];
        try (var compiler = new VulkanShaderCompiler()) {
            task = PlainMeshShader.task(compiler);
            for (int i = 0; i < programs.length; i++) {
                var target = Gpu.targets(GAME.get(i));
                if (target.size() != 1 || target.getFirst().blendFunction().isPresent() || GAME.get(i).getDepthStencilState() == null) return false;
                programs[i] = PlainMeshShader.compile(compiler, sources, GAME.get(i));
                if (programs[i] == null) {
                    LOGGER.info("Hidden terrain is drawn as well: the resource packs change the terrain shaders in an unknown way");
                    return false;
                }
            }
        }
        try (var stack = MemoryStack.stackPush()) {
            var handle = stack.mallocLong(1);
            var bindings = VkDescriptorSetLayoutBinding.calloc(PlainMeshShader.BINDINGS, stack);
            for (int i = 0; i < bindings.capacity(); i++) bindings.get(i).binding(i).descriptorCount(1).descriptorType(type(i)).stageFlags(STAGES | VK_SHADER_STAGE_FRAGMENT_BIT);
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings), null, handle));
            set = handle.get(0);
            var push = VkPushConstantRange.calloc(1, stack);
            push.get(0).stageFlags(STAGES).size(PlainMeshShader.PUSH_BYTES);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(set)).pPushConstantRanges(push), null, handle));
            layout = handle.get(0);
        }
        long taskModule = module(task);
        try {
            for (int i = 0; i < pipelines.length; i++) pipelines[i] = pipeline(GAME.get(i), taskModule, programs[i]);
        } finally { vkDestroyShaderModule(device, taskModule, null); }
        return true;
    }

    private long pipeline(RenderPipeline game, long task, PlainMeshShader.Programs programs) {
        long mesh = module(programs.mesh()), fragment = module(programs.fragment());
        try (var stack = MemoryStack.stackPush()) {
            var stages = VkPipelineShaderStageCreateInfo.calloc(3, stack);
            var main = stack.UTF8("main");
            stages.get(0).sType$Default().stage(VK_SHADER_STAGE_TASK_BIT_EXT).module(task).pName(main);
            stages.get(1).sType$Default().stage(VK_SHADER_STAGE_MESH_BIT_EXT).module(mesh).pName(main);
            stages.get(2).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(fragment).pName(main);
            var viewport = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().viewportCount(1).scissorCount(1);
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default().polygonMode(VK_POLYGON_MODE_FILL).lineWidth(1)
                    .cullMode(game.isCull() ? VK_CULL_MODE_BACK_BIT : VK_CULL_MODE_NONE).frontFace(VK_FRONT_FACE_CLOCKWISE);
            var samples = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
            var target = Gpu.targets(game).getFirst();
            var colors = VkPipelineColorBlendAttachmentState.calloc(1, stack);
            colors.get(0).colorWriteMask(VulkanConst.toVk(target));
            var blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default().pAttachments(colors);
            var state = game.getDepthStencilState();
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default().depthTestEnable(true).depthWriteEnable(state.writeDepth())
                    .depthCompareOp(VulkanConst.toVk(state.depthTest()));
            var rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default().colorAttachmentCount(1)
                    .pColorAttachmentFormats(stack.ints(VulkanConst.toVk(Gpu.format(target)))).depthAttachmentFormat(VK_FORMAT_D32_SFLOAT);
            var dynamic = VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default().pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
            var create = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            create.get(0).sType$Default().pNext(rendering.address()).pStages(stages).pViewportState(viewport).pRasterizationState(raster).pMultisampleState(samples)
                    .pColorBlendState(blend).pDepthStencilState(depth).pDynamicState(dynamic).layout(layout).basePipelineIndex(-1);
            var handle = stack.mallocLong(1);
            long start = System.nanoTime();
            check(vkCreateGraphicsPipelines(device, PipelineStore.handle(device), create, null, handle));
            PipelineStore.took(System.nanoTime() - start);
            return handle.get(0);
        } finally {
            vkDestroyShaderModule(device, mesh, null);
            vkDestroyShaderModule(device, fragment, null);
        }
    }

    private long module(byte[] bytes) {
        var code = MemoryUtil.memAlloc(bytes.length).put(bytes).flip();
        try (var stack = MemoryStack.stackPush()) {
            var handle = stack.mallocLong(1);
            check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code), null, handle));
            return handle.get(0);
        } finally { MemoryUtil.memFree(code); }
    }

    private static void check(int result) {
        if (result != VK_SUCCESS) throw new IllegalStateException("Drawing terrain in clusters failed: " + result);
    }

    /** The objects go once no submitted frame uses them. */
    void close() {
        made.join();
        drop(depths);
        depths = null;
        encoder.queueForDestroy(this);
    }

    @Override public void destroy() {
        for (long pipeline : pipelines) vkDestroyPipeline(device, pipeline, null);
        vkDestroyPipelineLayout(device, layout, null);
        vkDestroyDescriptorSetLayout(device, set, null);
    }
}
