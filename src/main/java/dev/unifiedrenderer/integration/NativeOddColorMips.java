package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import static org.lwjgl.vulkan.KHRDynamicRendering.*;
import static org.lwjgl.vulkan.KHRPushDescriptor.*;
import static org.lwjgl.vulkan.VK10.*;

final class NativeOddColorMips {
    private final VkDevice device = RendererDiagnostics.borrowedVulkanDevice().vkDevice();
    private final GraphicsPipelines.Graphics pipeline = new GraphicsPipelines.Graphics();
    private final List<VulkanGpuTextureView> views = new ArrayList<>();
    private long layout, sampler;

    /** Compiled modules are also written to {@code output} unless it is null. */
    void prepare(VulkanGpuTexture texture, Path output, String program) throws IOException {
        var frontend = RenderSystem.getDevice();
        var format = texture.getFormat();
        if (!device.getCapabilities().VK_KHR_push_descriptor
                || (texture.usage() & GpuTexture.USAGE_RENDER_ATTACHMENT) == 0
                || !format.hasColorAspect())
            throw new IllegalArgumentException("Mips of odd sizes are drawn and need a renderable color image");
        var vertex = compile(VulkanShaderCompiler.Stage.VERTEX, OddMipShader.vertex(true));
        var fragment = compile(VulkanShaderCompiler.Stage.FRAGMENT, OddMipShader.fragment(true));
        if (output != null) {
            Files.write(output.resolve("mips-" + program + ".vert.spv"), vertex, StandardOpenOption.CREATE_NEW);
            Files.write(output.resolve("mips-" + program + ".frag.spv"), fragment, StandardOpenOption.CREATE_NEW);
        }
        try (var stack = MemoryStack.stackPush()) {
            var outputHandle = stack.mallocLong(1);
            var bindings = VkDescriptorSetLayoutBinding.calloc(1, stack);
            bindings.get(0).binding(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                    .descriptorCount(1).stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings), null, outputHandle));
            layout = outputHandle.get(0);
            check(vkCreateSampler(device, VkSamplerCreateInfo.calloc(stack).sType$Default()
                    .minFilter(VK_FILTER_LINEAR).magFilter(VK_FILTER_LINEAR).mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).maxLod(0.0f), null, outputHandle));
            sampler = outputHandle.get(0);
            GraphicsPipelines.createMipPipeline(device, pipeline, vertex, fragment, layout, VulkanConst.toVk(format));
        }
        for (int mip = 0; mip < texture.getMipLevels(); mip++)
            views.add((VulkanGpuTextureView) frontend.createTextureView(texture, mip, 1));
    }

    private static byte[] compile(VulkanShaderCompiler.Stage stage, String source) {
        try (var compiler = new VulkanShaderCompiler()) {
            return compiler.compile("reference mip diagnostic", "odd-color-mips", stage, source).spirv();
        }
    }

    void draw(VkCommandBuffer commands, MemoryStack stack, int level, int width, int height) {
        var source = views.get(level - 1);
        var target = views.get(level);
        var rendering = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1);
        var colors = VkRenderingAttachmentInfoKHR.calloc(1, stack);
        colors.get(0).sType$Default().imageView(target.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE).storeOp(VK_ATTACHMENT_STORE_OP_STORE);
        rendering.renderArea().extent().set(width, height);
        rendering.pColorAttachments(colors);
        var viewport = VkViewport.calloc(1, stack);
        viewport.get(0).width(width).height(height).minDepth(0.0f).maxDepth(1.0f);
        var scissor = VkRect2D.calloc(1, stack);
        scissor.get(0).extent().set(width, height);
        var image = VkDescriptorImageInfo.calloc(1, stack);
        image.get(0).sampler(sampler).imageView(source.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
        var writes = VkWriteDescriptorSet.calloc(1, stack);
        writes.get(0).sType$Default().dstBinding(0).descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).pImageInfo(image);
        vkCmdBeginRenderingKHR(commands, rendering);
        vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.pipeline);
        vkCmdSetViewport(commands, 0, viewport);
        vkCmdSetScissor(commands, 0, scissor);
        vkCmdPushDescriptorSetKHR(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline.layout, 0, writes);
        vkCmdDraw(commands, 3, 1, 0, 0);
        vkCmdEndRenderingKHR(commands);
    }

    void destroy() {
        if (pipeline.pipeline != 0) vkDestroyPipeline(device, pipeline.pipeline, null);
        if (pipeline.layout != 0) vkDestroyPipelineLayout(device, pipeline.layout, null);
        if (pipeline.vertexModule != 0) vkDestroyShaderModule(device, pipeline.vertexModule, null);
        if (pipeline.fragmentModule != 0) vkDestroyShaderModule(device, pipeline.fragmentModule, null);
        if (sampler != 0) vkDestroySampler(device, sampler, null);
        if (layout != 0) vkDestroyDescriptorSetLayout(device, layout, null);
        for (var view : views.reversed()) view.close();
    }

    private static void check(int result) {
        if (result != VK_SUCCESS) throw new IllegalStateException("Odd mip Vulkan setup failed: " + result);
    }
}
