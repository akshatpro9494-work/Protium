package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.VK10.*;

/** The farthest depth of each part of a picture, against which clusters of terrain are tested; see {@link TerrainMeshShader#depthReduction}. */
public final class FarthestDepths {
    private final VkDevice device;
    private final NativeSamplers samplers;
    public final int width, height;
    private final VulkanGpuBuffer buffer;
    private final long set, layout, module, pipeline;

    public FarthestDepths(VkDevice device, int width, int height) {
        this.device = device;
        this.width = width;
        this.height = height;
        samplers = new NativeSamplers(device);
        byte[] compute;
        try (var compiler = new VulkanShaderCompiler()) {
            compute = compiler.compile("Protium", "farthest-depth.comp", VulkanShaderCompiler.Stage.COMPUTE,
                    TerrainMeshShader.depthReduction(), VulkanShaderCompiler.Optimization.SIZE).spirv();
        }
        buffer = (VulkanGpuBuffer) RenderSystem.getDevice().createBuffer(() -> "Unified farthest depths", GpuBuffer.USAGE_VERTEX,
                (long) TerrainMeshShader.depths(width, height) * Float.BYTES);
        try (var stack = MemoryStack.stackPush()) {
            var handle = stack.mallocLong(1);
            var bindings = VkDescriptorSetLayoutBinding.calloc(2, stack);
            for (int i = 0; i < 2; i++) bindings.get(i).binding(i).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                    .descriptorType(i == 0 ? VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings), null, handle));
            set = handle.get(0);
            var push = VkPushConstantRange.calloc(1, stack);
            push.get(0).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(2 * Integer.BYTES);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(set))
                    .pPushConstantRanges(push), null, handle));
            layout = handle.get(0);
            var code = MemoryUtil.memAlloc(compute.length).put(compute).flip();
            try { check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code), null, handle)); }
            finally { MemoryUtil.memFree(code); }
            module = handle.get(0);
            var create = VkComputePipelineCreateInfo.calloc(1, stack);
            create.get(0).sType$Default().layout(layout).stage().sType$Default().module(module)
                    .stage(VK_SHADER_STAGE_COMPUTE_BIT).pName(stack.UTF8("main"));
            check(vkCreateComputePipelines(device, PipelineStore.handle(device), create, null, handle));
            pipeline = handle.get(0);
        }
    }

    public VulkanGpuBuffer buffer() { return buffer; }

    /** Finds the farthest depths of {@code depth}, outside of rendering. */
    public void reduce(VkCommandBuffer commands, VulkanGpuTextureView depth) {
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            var writes = VkWriteDescriptorSet.calloc(2, stack);
            var image = VkDescriptorImageInfo.calloc(1, stack);
            image.get(0).sampler(samplers.get(false, false, false, 1)).imageView(depth.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            writes.get(0).sType$Default().dstBinding(0).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(image);
            write(writes.get(1), stack, 1, buffer.vkBuffer(), 0, buffer.size());
            vkCmdPushDescriptorSetKHR(commands, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, writes);
            vkCmdPushConstants(commands, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.ints(width, height));
            int[] groups = TerrainMeshShader.groups(width, height);
            vkCmdDispatch(commands, groups[0], groups[1], 1);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
        }
    }

    private static void write(VkWriteDescriptorSet write, MemoryStack stack, int binding, long buffer, long offset, long bytes) {
        var info = VkDescriptorBufferInfo.calloc(1, stack);
        info.get(0).buffer(buffer).offset(offset).range(bytes);
        write.sType$Default().dstBinding(binding).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(info);
    }

    private static void check(int result) {
        if (result != VK_SUCCESS) throw new IllegalStateException("Could not prepare the search for hidden terrain: " + result);
    }

    /** The game destroys the buffer after its last submission that uses it. */
    public void close() { buffer.close(); }

    /** Once no submitted frame uses this. */
    public void destroy() {
        vkDestroyPipeline(device, pipeline, null);
        vkDestroyShaderModule(device, module, null);
        vkDestroyPipelineLayout(device, layout, null);
        vkDestroyDescriptorSetLayout(device, set, null);
        samplers.destroy();
    }
}
