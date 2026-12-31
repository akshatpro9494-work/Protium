package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.TerrainMeshShader;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkWriteDescriptorSet;

import static org.lwjgl.vulkan.EXTMeshShader.*;
import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Draws opaque terrain with task and mesh shaders ({@link TerrainMeshShader}): the GPU reads the terrain pages itself, in
 * clusters of a few faces, and leaves out those that are outside of the view or behind something.
 *
 * <p>No cluster is ever missing. Solid terrain first draws what the last frame saw. {@link FarthestDepths} then finds the farthest
 * depth of each part of the picture, all clusters are tested against it, and what is seen but was not drawn yet follows in
 * the same frame. Cutout terrain comes after that and is tested against the same depths.
 *
 * <p>The buffers are pushed for each page, so nothing is created while drawing.
 */
final class TerrainMeshes {
    /**
     * Off by default: with a shader pack the average rises by 3 % at 32 chunks and the slowest frames get slower.
     * Asked of the game's device before it exists, so this cannot change while the game runs.
     */
    static final boolean ENABLED = GraphicsStorageFeatures.requested()
            && dev.unifiedrenderer.settings.Setting.MESH_SHADERS.on();
    /** Leaves out clusters that cannot be seen. */
    static final boolean CULLING = dev.unifiedrenderer.settings.Setting.OCCLUSION.on();
    static final int STAGES = VK_SHADER_STAGE_TASK_BIT_EXT | VK_SHADER_STAGE_MESH_BIT_EXT, PUSH_BYTES = 2 * Integer.BYTES;

    private final VkDevice device;
    final byte[] task;
    /** Of the set that holds the terrain. */
    final long layout;
    private final FarthestDepths depths;

    TerrainMeshes(VkDevice device, int width, int height) {
        this.device = device;
        try (var compiler = new VulkanShaderCompiler()) {
            task = compiler.compile("Protium", "terrain.task", VulkanShaderCompiler.Stage.TASK, TerrainMeshShader.task(),
                    VulkanShaderCompiler.Optimization.SIZE).spirv();
        }
        depths = new FarthestDepths(device, width, height);
        try (var stack = MemoryStack.stackPush()) { layout = set(stack); }
    }

    private long set(MemoryStack stack) {
        var bindings = VkDescriptorSetLayoutBinding.calloc(TerrainMeshShader.BINDINGS, stack);
        for (int i = 0; i < bindings.capacity(); i++) bindings.get(i).binding(i).descriptorCount(1).stageFlags(STAGES).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
        var handle = stack.mallocLong(1);
        check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings), null, handle));
        return handle.get(0);
    }

    /** The data of one frame that all pages share. */
    record View(FrameMemory.Slice rows, FrameMemory.Slice draws, FrameMemory.Slice view) {}

    /**
     * Draws {@code count} commands from {@code first} on, which all read {@code page}.
     *
     * @param mode which clusters: see {@link TerrainMeshShader#ALL}
     */
    void draw(VkCommandBuffer commands, long pipelineLayout, VulkanGpuBuffer page, View view, int mode, int first, int count) {
        try (var stack = MemoryStack.stackPush()) {
            var writes = VkWriteDescriptorSet.calloc(TerrainMeshShader.BINDINGS, stack);
            write(writes.get(0), stack, TerrainMeshShader.QUADS, page.vkBuffer(), 0, page.size());
            write(writes.get(1), stack, TerrainMeshShader.ROWS, view.rows().handle(), view.rows().offset(), view.rows().size());
            write(writes.get(2), stack, TerrainMeshShader.COMMANDS, view.draws().handle(), view.draws().offset(), view.draws().size());
            write(writes.get(3), stack, TerrainMeshShader.VIEW, view.view().handle(), view.view().offset(), view.view().size());
            write(writes.get(4), stack, TerrainMeshShader.FARTHEST, depths.buffer().vkBuffer(), 0, depths.buffer().size());
            vkCmdPushDescriptorSetKHR(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, TerrainMeshShader.SET, writes);
            vkCmdPushConstants(commands, pipelineLayout, STAGES, 0, stack.ints(first, mode));
            vkCmdDrawMeshTasksEXT(commands, count, 1, 1);
        }
    }

    void reduce(VkCommandBuffer commands, VulkanGpuTextureView depth) { depths.reduce(commands, depth); }

    private static void write(VkWriteDescriptorSet write, MemoryStack stack, int binding, long buffer, long offset, long bytes) {
        var info = VkDescriptorBufferInfo.calloc(1, stack);
        info.get(0).buffer(buffer).offset(offset).range(bytes);
        write.sType$Default().dstBinding(binding).descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).pBufferInfo(info);
    }

    private static void check(int result) {
        if (result != VK_SUCCESS) throw new IllegalStateException("Could not prepare the mesh shaders of the terrain: " + result);
    }

    /** The game destroys the buffer after its last submission that uses it. */
    void close() { depths.close(); }

    void destroy() {
        depths.destroy();
        vkDestroyDescriptorSetLayout(device, layout, null);
    }
}
