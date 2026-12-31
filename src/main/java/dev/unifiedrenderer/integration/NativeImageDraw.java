package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import static org.lwjgl.vulkan.KHRDynamicRendering.*;
import static org.lwjgl.vulkan.KHRPushDescriptor.*;
import static org.lwjgl.vulkan.VK10.*;

/** One of the renderer's own shaders, drawn over a whole image. It reads other images and one number. */
final class NativeImageDraw {
    /** The number arrives as the bits of the first instance, which spares the pipeline a uniform. */
    private static final String VERTEX = """
            #version 450
            layout(location = 0) flat out float value;
            void main() {
                value = intBitsToFloat(gl_InstanceIndex);
                gl_Position = vec4(vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2) * 2.0 - 1.0, 0.0, 1.0);
            }
            """;

    private final VkDevice device = RendererDiagnostics.borrowedVulkanDevice().vkDevice();
    private final GraphicsPipelines.Graphics pipeline = new GraphicsPipelines.Graphics();
    private final long sampler, layout;

    /**
     * @param fragment its images are at the bindings from zero, {@code value} at input 0 and its color at output 0
     * @param sampler  owned by the caller
     */
    NativeImageDraw(String name, String fragment, int images, long sampler, GpuFormat format) {
        this.sampler = sampler;
        byte[] vertexCode, fragmentCode;
        try (var compiler = new VulkanShaderCompiler()) {
            vertexCode = compiler.compile("protium", name, VulkanShaderCompiler.Stage.VERTEX, VERTEX).spirv();
            fragmentCode = compiler.compile("protium", name, VulkanShaderCompiler.Stage.FRAGMENT, fragment).spirv();
        }
        try (var stack = MemoryStack.stackPush()) {
            var bindings = VkDescriptorSetLayoutBinding.calloc(images, stack);
            for (int i = 0; i < images; i++) bindings.get(i).binding(i).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
            var handle = stack.mallocLong(1);
            int result = vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings), null, handle);
            if (result != VK_SUCCESS) throw new IllegalStateException("Could not prepare " + name + ": " + result);
            layout = handle.get(0);
        }
        GraphicsPipelines.createMipPipeline(device, pipeline, vertexCode, fragmentCode, layout, VulkanConst.toVk(format));
    }

    /** The caller sets the barriers around it. All images are in the general layout. */
    void record(VkCommandBuffer commands, MemoryStack stack, VulkanGpuTextureView target, float value, VulkanGpuTextureView... images) {
        int width = target.getWidth(0), height = target.getHeight(0);
        var rendering = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1);
        var colors = VkRenderingAttachmentInfoKHR.calloc(1, stack);
        colors.get(0).sType$Default().imageView(target.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK_ATTACHMENT_STORE_OP_STORE);
        rendering.renderArea().extent().set(width, height);
        rendering.pColorAttachments(colors);
        var viewport = VkViewport.calloc(1, stack);
        viewport.get(0).width(width).height(height).minDepth(0).maxDepth(1);
        var scissor = VkRect2D.calloc(1, stack);
        scissor.get(0).extent().set(width, height);
        var writes = VkWriteDescriptorSet.calloc(images.length, stack);
        for (int i = 0; i < images.length; i++) {
            var image = VkDescriptorImageInfo.calloc(1, stack);
            image.get(0).sampler(sampler).imageView(images[i].vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            writes.get(i).sType$Default().dstBinding(i).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(image);
        }
        vkCmdBeginRenderingKHR(commands, rendering);
        vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.pipeline);
        vkCmdSetViewport(commands, 0, viewport);
        vkCmdSetScissor(commands, 0, scissor);
        vkCmdPushDescriptorSetKHR(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout, 0, writes);
        vkCmdDraw(commands, 3, 1, 0, Float.floatToRawIntBits(value));
        vkCmdEndRenderingKHR(commands);
    }

    /** Only once no submitted frame uses it. */
    void destroy() {
        if (pipeline.pipeline != 0) vkDestroyPipeline(device, pipeline.pipeline, null);
        if (pipeline.layout != 0) vkDestroyPipelineLayout(device, pipeline.layout, null);
        if (pipeline.vertexModule != 0) vkDestroyShaderModule(device, pipeline.vertexModule, null);
        if (pipeline.fragmentModule != 0) vkDestroyShaderModule(device, pipeline.fragmentModule, null);
        vkDestroyDescriptorSetLayout(device, layout, null);
    }
}
