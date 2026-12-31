package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Pipelines;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.integration.scene.FeatureState;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.PackRuntimePlan;
import dev.unifiedrenderer.shader.runtime.PackShadowRasterProgram;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

import java.util.List;

import static org.lwjgl.vulkan.KHRDynamicRendering.*;
import static org.lwjgl.vulkan.EXTMeshShader.*;
import static org.lwjgl.vulkan.VK10.*;

/** Graphics pipelines with dynamic rendering, and the vertex inputs and attachments they are made for. */
final class GraphicsPipelines {
    private GraphicsPipelines() {}

    record Attribute(int location, int format, int offset, int binding) {
        Attribute(int location, int format, int offset) { this(location, format, offset, 0); }
    }
    static final class Graphics {
        /** The vertex or mesh shader, and the task shader before a mesh shader. */
        long vertexModule, taskModule;
        long fragmentModule, layout, pipeline;
        /** Takes the place of the program's fragment shader; the vertex shader and the layout then belong to the original. */
        private byte[] fragment;

        /** The same pipeline with another fragment shader, still to be created. It must go before this one. */
        Graphics version(byte[] fragment) {
            var result = new Graphics();
            result.vertexModule = vertexModule;
            result.taskModule = taskModule;
            result.layout = layout;
            result.fragment = fragment;
            return result;
        }

        /** On the game's retirement queue. */
        void destroy(VkDevice device) {
            if (pipeline != 0) vkDestroyPipeline(device, pipeline, null);
            if (layout != 0 && fragment == null) vkDestroyPipelineLayout(device, layout, null);
            if (vertexModule != 0 && fragment == null) vkDestroyShaderModule(device, vertexModule, null);
            if (taskModule != 0 && fragment == null) vkDestroyShaderModule(device, taskModule, null);
            if (fragmentModule != 0) vkDestroyShaderModule(device, fragmentModule, null);
        }
    }

    static void createShadowRasterPipeline(VkDevice device, Graphics graphics, PackShadowRasterProgram.Compiled program, PackPrepareProgram.Stage vertex,
                                           long descriptorLayout, int stride, List<Attribute> attributes, int size) {
        var formats = new int[program.contract().outputs().size()];
        java.util.Arrays.fill(formats, VK_FORMAT_R8G8B8A8_UNORM);
        createGraphicsPipeline(device, graphics, vertex, program.fragment(), descriptorLayout, stride, attributes, size, size, false,
                new TerrainRasterState(formats,
                        VK_COMPARE_OP_LESS_OR_EQUAL, VK_CULL_MODE_NONE, VK_FRONT_FACE_CLOCKWISE));
    }

    /** For the recorded replays, which draw top-down. */
    static void createTerrainRasterPipeline(VkDevice device, Graphics graphics, PackPrepareProgram.Stage vertex, PackPrepareProgram.Stage fragment,
                                             long descriptorLayout, int stride, List<Attribute> attributes, int width, int height, boolean trace) {
        int[] formats = trace ? new int[]{VK_FORMAT_B10G11R11_UFLOAT_PACK32, VK_FORMAT_R8G8B8A8_UNORM,
                VK_FORMAT_R8G8B8A8_SNORM, VK_FORMAT_R16G16B16A16_SFLOAT, VK_FORMAT_R32G32B32A32_SFLOAT, VK_FORMAT_R32G32B32A32_SFLOAT}
                : new int[]{VK_FORMAT_B10G11R11_UFLOAT_PACK32, VK_FORMAT_R8G8B8A8_UNORM, VK_FORMAT_R8G8B8A8_SNORM, VK_FORMAT_R16G16B16A16_SFLOAT};
        createGraphicsPipeline(device, graphics, vertex, fragment, descriptorLayout, stride, attributes, width, height, false,
                new TerrainRasterState(formats,
                        VK_COMPARE_OP_GREATER_OR_EQUAL, VK_CULL_MODE_BACK_BIT, VK_FRONT_FACE_COUNTER_CLOCKWISE));
    }

    static void createSceneRasterPipeline(VkDevice device, Graphics graphics, PackTerrainSceneProgram.Compiled program,
                                          long layout, int stride, List<Attribute> attributes, int width, int height,
                                          int[] formats, boolean depthWrite, int cullMode, List<Boolean> blend) {
        createSceneRasterPipeline(device, graphics, program, layout, stride, attributes, width, height, formats, depthWrite,
                cullMode, blend, SceneMode.STANDARD);
    }

    static void createSceneRasterPipeline(VkDevice device, Graphics graphics, PackTerrainSceneProgram.Compiled program,
                                          long layout, int stride, List<Attribute> attributes, int width, int height,
                                          int[] formats, boolean depthWrite, int cullMode, List<Boolean> blend, SceneMode mode) {
        createGraphicsPipeline(device, graphics, program.vertex(), program.fragment(), layout, stride, attributes, width, height,
                false, new TerrainRasterState(formats, VK_COMPARE_OP_GREATER_OR_EQUAL, cullMode,
                VK_FRONT_FACE_CLOCKWISE, true, depthWrite, blend, mode));
    }

    /** Opaque terrain in two steps. @param fragment the shader of the step, with the inputs of the program's own */
    static void createTerrainPipeline(VkDevice device, Graphics graphics, PackTerrainSceneProgram.Compiled program, byte[] fragment,
                                      long layout, int stride, List<Attribute> attributes, int width, int height, int[] formats, SceneMode mode) {
        boolean visible = mode == SceneMode.VISIBLE;
        createGraphicsPipeline(device, graphics, program.vertex().module().spirv(), fragment, layout, stride, attributes, width, height, false,
                new TerrainRasterState(formats, visible ? VK_COMPARE_OP_EQUAL : VK_COMPARE_OP_GREATER_OR_EQUAL, VK_CULL_MODE_BACK_BIT,
                        VK_FRONT_FACE_CLOCKWISE, true, !visible, List.of(), mode), false);
    }

    /** The opaque terrain of {@code program}, drawn by {@link TerrainMeshes#draw}. */
    static void createMeshPipeline(VkDevice device, Graphics graphics, PackTerrainSceneProgram.Compiled program, TerrainMeshes meshes,
                                   long layout, int width, int height, int[] formats) {
        createGraphicsPipeline(device, graphics, program.mesh().orElseThrow().spirv(), program.fragment().module().spirv(), layout, 0, List.of(),
                width, height, false, new TerrainRasterState(formats, VK_COMPARE_OP_GREATER_OR_EQUAL, VK_CULL_MODE_BACK_BIT,
                        VK_FRONT_FACE_CLOCKWISE, true, true, List.of()), false, null, meshes);
    }

    static void createFeaturePipeline(VkDevice device, Graphics graphics, PackTerrainSceneProgram.Compiled program, long layout, int stride,
                                      List<Attribute> attributes, int width, int height, int[] formats, FeatureState state) {
        createGraphicsPipeline(device, graphics, program.vertex(), program.fragment(), layout, stride, attributes, width, height, false,
                new TerrainRasterState(formats, state.depthOp(), state.cull(), VK_FRONT_FACE_CLOCKWISE, true, state.depthWrite(),
                        List.of(), SceneMode.STANDARD, state));
    }

    static void recordIndexedScene(VkCommandBuffer commands, MemoryStack stack, Graphics graphics, DescriptorBinding descriptors,
                                   FrameMemory.Slice vertex, FrameMemory.Slice index, int first, int count,
                                   List<VulkanGpuTextureView> views, VulkanGpuTextureView depth) {
        beginScene(commands, stack, graphics, descriptors, vertex.handle(), vertex.offset(), views, depth);
        vkCmdBindIndexBuffer(commands, index.handle(), index.offset(), VK_INDEX_TYPE_UINT32);
        vkCmdDrawIndexed(commands, count, 1, first, 0, 0);
        vkCmdEndRenderingKHR(commands);
    }

    /** @param buffer the instances, for a pipeline in {@link SceneMode#INSTANCED} */
    static void recordInstancedScene(VkCommandBuffer commands, MemoryStack stack, Graphics graphics, DescriptorBinding descriptors,
                                     long buffer, int vertices, int instances, List<VulkanGpuTextureView> views, VulkanGpuTextureView depth) {
        beginScene(commands, stack, graphics, descriptors, buffer, 0, views, depth);
        vkCmdDraw(commands, vertices, instances, 0, 0);
        vkCmdEndRenderingKHR(commands);
    }

    private static void beginScene(VkCommandBuffer commands, MemoryStack stack, Graphics graphics, DescriptorBinding descriptors,
                                   long buffer, long offset, List<VulkanGpuTextureView> views, VulkanGpuTextureView depth) {
        var colors = VkRenderingAttachmentInfoKHR.calloc(views.size(), stack);
        for (int i = 0; i < views.size(); i++) loadStoreSceneAttachment(colors.get(i), views.get(i));
        var depthInfo = VkRenderingAttachmentInfoKHR.calloc(stack);
        loadStoreSceneAttachment(depthInfo, depth);
        var info = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1)
                .pColorAttachments(colors).pDepthAttachment(depthInfo);
        info.renderArea().extent().set(depth.getWidth(0), depth.getHeight(0));
        vkCmdBeginRenderingKHR(commands, info);
        vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, graphics.pipeline);
        descriptors.bind(commands, graphics.layout);
        vkCmdBindVertexBuffers(commands, 0, stack.longs(buffer), stack.longs(offset));
    }

    private static void loadStoreSceneAttachment(VkRenderingAttachmentInfo info, VulkanGpuTextureView view) {
        info.sType$Default().imageView(view.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE);
    }

    static void createFullscreenPipeline(VkDevice device, Graphics graphics, PackPrepareProgram.Stage vertex,
                                         PackPrepareProgram.Stage fragment, long descriptorLayout, int stride,
                                         List<Attribute> attributes, int[] formats) {
        createGraphicsPipeline(device, graphics, vertex.module().spirv(), fragment.module().spirv(), descriptorLayout, stride, attributes, 1, 1,
                false, new TerrainRasterState(formats, VK_COMPARE_OP_ALWAYS, VK_CULL_MODE_NONE, VK_FRONT_FACE_CLOCKWISE, false), true);
    }

    record SkyRasterState(int topology, int compareOp, boolean depthTest, boolean depthWrite, int culling,
                          boolean blend, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {}

    static void createSkyRasterPipeline(VkDevice device, Graphics graphics, PackPrepareProgram.Stage vertex,
                                        PackPrepareProgram.Stage fragment, long descriptorLayout, int stride,
                                        List<Attribute> attributes, int width, int height, int[] formats,
                                        List<Boolean> blend, SkyRasterState sky) {
        createGraphicsPipeline(device, graphics, vertex.module().spirv(), fragment.module().spirv(),
                descriptorLayout, stride, attributes, width, height, false,
                new TerrainRasterState(formats, sky.compareOp(), sky.culling(), VK_FRONT_FACE_CLOCKWISE, true,
                        sky.depthWrite(), blend), false, sky, null);
    }

    /** Records the pack quad into already routed attachments. The caller owns synchronization and submission. */
    static void recordFullscreenDraw(VkCommandBuffer commands, Graphics graphics, DescriptorBinding descriptors,
                                     VulkanGpuBuffer vertices, VulkanGpuBuffer indices,
                                     List<VulkanGpuTextureView> targets, int width, int height) {
        recordFullscreenDraw(commands, graphics, descriptors, vertices, indices, targets, width, height, PackRuntimePlan.Viewport.FULL.on(width, height), 0, 0);
    }

    static void recordFullscreenDraw(VkCommandBuffer commands, Graphics graphics, DescriptorBinding descriptors,
                                     VulkanGpuBuffer vertices, VulkanGpuBuffer indices,
                                     List<VulkanGpuTextureView> targets, int width, int height, PackRuntimePlan.Area area,
                                     long queryPool, int query) {
        require(!targets.isEmpty() && width > 0 && height > 0, "Invalid pack fullscreen destinations");
        try (var stack = MemoryStack.stackPush()) {
            var attachments = VkRenderingAttachmentInfoKHR.calloc(targets.size(), stack);
            for (int slot = 0; slot < targets.size(); slot++) {
                var target = targets.get(slot);
                require(target.getWidth(0) == width && target.getHeight(0) == height, "Fullscreen destination extent differs");
                attachments.get(slot).sType$Default().imageView(target.vkImageView()).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                        .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD).storeOp(VK_ATTACHMENT_STORE_OP_STORE);
            }
            var rendering = VkRenderingInfoKHR.calloc(stack).sType$Default().layerCount(1).pColorAttachments(attachments);
            rendering.renderArea().extent().set(width, height);
            vkCmdBeginRenderingKHR(commands, rendering);
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_GRAPHICS, graphics.pipeline);
            var viewport = VkViewport.calloc(1, stack);
            viewport.get(0).x(area.x()).y(area.y()).width(area.width()).height(area.height()).minDepth(0).maxDepth(1);
            vkCmdSetViewport(commands, 0, viewport);
            var scissor = VkRect2D.calloc(1, stack);
            scissor.get(0).extent().set(width, height);
            vkCmdSetScissor(commands, 0, scissor);
            descriptors.bind(commands, graphics.layout);
            vkCmdBindVertexBuffers(commands, 0, stack.longs(vertices.vkBuffer()), stack.longs(0));
            vkCmdBindIndexBuffer(commands, indices.vkBuffer(), 0, VK_INDEX_TYPE_UINT16);
            if (queryPool != 0) vkCmdBeginQuery(commands, queryPool, query, 0);
            vkCmdDrawIndexed(commands, 6, 1, 0, 0, 0);
            if (queryPool != 0) vkCmdEndQuery(commands, queryPool, query);
            vkCmdEndRenderingKHR(commands);
        }
    }

    /**
     * {@code INSTANCED}: each element of binding zero is an instance instead of a vertex. {@code DEPTH}: writes no colors.
     * {@code VISIBLE}: draws only what {@code DEPTH} left in front.
     */
    enum SceneMode { STANDARD, WORLD_BORDER, INSTANCED, DEPTH, VISIBLE }

    /** @param feature a feature draw's blending, color mask and depth bias, null for the other passes */
    private record TerrainRasterState(int[] formats, int depthOp, int culling, int frontFace, boolean depthEnabled,
                                      boolean depthWrite, List<Boolean> blend, SceneMode mode, FeatureState feature) {
        TerrainRasterState(int[] formats, int depthOp, int culling, int frontFace, boolean depthEnabled,
                           boolean depthWrite, List<Boolean> blend, SceneMode mode) {
            this(formats, depthOp, culling, frontFace, depthEnabled, depthWrite, blend, mode, null);
        }
        TerrainRasterState(int[] formats, int depthOp, int culling, int frontFace, boolean depthEnabled,
                           boolean depthWrite, List<Boolean> blend) {
            this(formats, depthOp, culling, frontFace, depthEnabled, depthWrite, blend, SceneMode.STANDARD);
        }
        TerrainRasterState(int[] formats, int depthOp, int culling, int frontFace, boolean depthEnabled) {
            this(formats, depthOp, culling, frontFace, depthEnabled, depthEnabled, List.of());
        }

        TerrainRasterState(int[] formats, int depthOp, int culling, int frontFace) {
            this(formats, depthOp, culling, frontFace, true);
        }
    }

    private static void createGraphicsPipeline(VkDevice device, Graphics graphics, PackPrepareProgram.Stage vertex, PackPrepareProgram.Stage fragment,
                                               long descriptorLayout, int stride, List<Attribute> attributes, int width, int height,
                                               boolean discardRasterization, TerrainRasterState rasterState) {
        createGraphicsPipeline(device, graphics, vertex.module().spirv(), discardRasterization ? null : fragment.module().spirv(),
                descriptorLayout, stride, attributes, width, height, discardRasterization, rasterState, false);
    }

    static void createMipPipeline(VkDevice device, Graphics graphics, byte[] vertex, byte[] fragment,
                                  long descriptorLayout, int format) {
        createGraphicsPipeline(device, graphics, vertex, fragment, descriptorLayout, 0, List.of(), 1, 1, false,
                new TerrainRasterState(new int[]{format}, VK_COMPARE_OP_ALWAYS, VK_CULL_MODE_NONE,
                        VK_FRONT_FACE_CLOCKWISE, false), true);
    }

    private static void createGraphicsPipeline(VkDevice device, Graphics graphics, byte[] vertex, byte[] fragment,
                                               long descriptorLayout, int stride, List<Attribute> attributes, int width, int height,
                                               boolean discardRasterization, TerrainRasterState rasterState, boolean dynamicViewport) {
        createGraphicsPipeline(device, graphics, vertex, fragment, descriptorLayout, stride, attributes, width, height,
                discardRasterization, rasterState, dynamicViewport, null, null);
    }

    private static void createGraphicsPipeline(VkDevice device, Graphics graphics, byte[] vertex, byte[] fragment,
                                               long descriptorLayout, int stride, List<Attribute> attributes, int width, int height,
                                               boolean discardRasterization, TerrainRasterState rasterState, boolean dynamicViewport,
                                               SkyRasterState sky, TerrainMeshes meshes) {
        try (var stack = MemoryStack.stackPush()) {
            boolean version = graphics.fragment != null;
            if (!version) graphics.vertexModule = shaderModule(device, vertex);
            if (!version && meshes != null) graphics.taskModule = shaderModule(device, meshes.task);
            if (!discardRasterization) graphics.fragmentModule = shaderModule(device, version ? graphics.fragment : fragment);
            var handle = stack.mallocLong(1);
            if (!version) {
                var layout = VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(descriptorLayout));
                if (meshes != null) {
                    var push = VkPushConstantRange.calloc(1, stack);
                    push.get(0).stageFlags(TerrainMeshes.STAGES).size(TerrainMeshes.PUSH_BYTES);
                    layout.pSetLayouts(stack.longs(descriptorLayout, meshes.layout)).pPushConstantRanges(push);
                }
                check(vkCreatePipelineLayout(device, layout, null, handle), "create pack graphics pipeline layout");
                graphics.layout = handle.get(0);
            }
            var stages = VkPipelineShaderStageCreateInfo.calloc(discardRasterization ? 1 : meshes == null ? 2 : 3, stack);
            if (meshes != null) stages.get(2).sType$Default().stage(VK_SHADER_STAGE_TASK_BIT_EXT).module(graphics.taskModule).pName(stack.UTF8("main"));
            stages.get(0).sType$Default().stage(meshes == null ? VK_SHADER_STAGE_VERTEX_BIT : VK_SHADER_STAGE_MESH_BIT_EXT).module(graphics.vertexModule).pName(stack.UTF8("main"));
            if (!discardRasterization)
                stages.get(1).sType$Default().stage(VK_SHADER_STAGE_FRAGMENT_BIT).module(graphics.fragmentModule).pName(stack.UTF8("main"));
            var input = VkPipelineVertexInputStateCreateInfo.calloc(stack).sType$Default();
            if (!attributes.isEmpty()) {
                // 0: vertices; 1: what all vertices share; ResidentTerrain.INSTANCE_BINDING: one row per section; GameModelVertices.MIDDLES.
                int[] used = attributes.stream().mapToInt(Attribute::binding).distinct().sorted().toArray();
                var bindings = VkVertexInputBindingDescription.calloc(used.length, stack);
                for (int i = 0; i < used.length; i++) {
                    boolean instance = used[i] == ResidentTerrain.INSTANCE_BINDING;
                    boolean stepped = instance || rasterState != null && rasterState.mode() == SceneMode.INSTANCED;
                    bindings.get(i).binding(used[i]).stride(used[i] == 0 ? stride : instance
                                    ? dev.unifiedrenderer.integration.scene.ResidentTerrainLayout.INSTANCE_STRIDE
                                    : used[i] == GameModelVertices.MIDDLES ? GameModelVertices.MIDDLE_STRIDE : 0)
                            .inputRate(stepped ? VK_VERTEX_INPUT_RATE_INSTANCE : VK_VERTEX_INPUT_RATE_VERTEX);
                }
                var nativeAttributes = VkVertexInputAttributeDescription.calloc(attributes.size(), stack);
                for (int i = 0; i < attributes.size(); i++) {
                    var attribute = attributes.get(i);
                    nativeAttributes.get(i).binding(attribute.binding()).location(attribute.location()).format(attribute.format()).offset(attribute.offset());
                }
                input.pVertexBindingDescriptions(bindings).pVertexAttributeDescriptions(nativeAttributes);
            }
            var assembly = VkPipelineInputAssemblyStateCreateInfo.calloc(stack).sType$Default()
                    .topology(sky == null ? VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST : sky.topology());
            var viewports = VkViewport.calloc(1, stack);
            viewports.get(0).width(width).height(height).minDepth(0).maxDepth(1);
            var scissors = VkRect2D.calloc(1, stack);
            scissors.get(0).extent().set(width, height);
            var viewport = VkPipelineViewportStateCreateInfo.calloc(stack).sType$Default().pViewports(viewports).pScissors(scissors);
            var raster = VkPipelineRasterizationStateCreateInfo.calloc(stack).sType$Default().polygonMode(VK_POLYGON_MODE_FILL)
                    .lineWidth(1).cullMode(rasterState == null ? VK_CULL_MODE_NONE : rasterState.culling())
                    .frontFace(rasterState == null ? VK_FRONT_FACE_CLOCKWISE : rasterState.frontFace())
                    .rasterizerDiscardEnable(discardRasterization);
            var feature = rasterState == null ? null : rasterState.feature();
            if (feature != null && feature.biased())
                raster.depthBiasEnable(true).depthBiasSlopeFactor(feature.biasSlope()).depthBiasConstantFactor(feature.biasConstant());
            if (rasterState != null && rasterState.mode() == SceneMode.WORLD_BORDER && Pipelines.BORDER_DEPTH_BIAS != 0)
                raster.depthBiasEnable(true).depthBiasSlopeFactor(Pipelines.BORDER_DEPTH_BIAS).depthBiasConstantFactor(Pipelines.BORDER_DEPTH_BIAS);
            var multisample = VkPipelineMultisampleStateCreateInfo.calloc(stack).sType$Default().rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
            var blend = VkPipelineColorBlendStateCreateInfo.calloc(stack).sType$Default();
            var rendering = VkPipelineRenderingCreateInfoKHR.calloc(stack).sType$Default();
            var depth = VkPipelineDepthStencilStateCreateInfo.calloc(stack).sType$Default();
            if (rasterState != null) {
                rendering.pColorAttachmentFormats(stack.ints(rasterState.formats()))
                        .depthAttachmentFormat(rasterState.depthEnabled() ? VK_FORMAT_D32_SFLOAT : VK_FORMAT_UNDEFINED);
                var colors = VkPipelineColorBlendAttachmentState.calloc(rasterState.formats().length, stack);
                for (int i = 0; i < colors.capacity(); i++) {
                    // The water mask of a boat: Iris on 26.3 masks only draw buffer 0 and the others keep writing; on 26.2 and 26.4 none is written.
                    boolean masked = (i == 0 || Pipelines.COLORLESS_EVERYWHERE) && feature != null && !feature.writesColor() || rasterState.mode() == SceneMode.DEPTH;
                    var color = colors.get(i).colorWriteMask(masked ? 0 : VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT
                            | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT);
                    if (!rasterState.blend().isEmpty() && rasterState.blend().get(i)) {
                        color.blendEnable(true).colorBlendOp(VK_BLEND_OP_ADD).alphaBlendOp(VK_BLEND_OP_ADD)
                                .srcColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA).dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
                                .srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE).dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA);
                        // Witnessed: SRC_ALPHA, ONE for color and ONE, ZERO for alpha.
                        if (rasterState.mode() == SceneMode.WORLD_BORDER) color.dstColorBlendFactor(VK_BLEND_FACTOR_ONE)
                                .srcAlphaBlendFactor(VK_BLEND_FACTOR_ONE).dstAlphaBlendFactor(VK_BLEND_FACTOR_ZERO);
                        if (sky != null) color.srcColorBlendFactor(sky.srcRgb()).dstColorBlendFactor(sky.dstRgb())
                                .srcAlphaBlendFactor(sky.srcAlpha()).dstAlphaBlendFactor(sky.dstAlpha());
                    }
                    var function = feature == null ? null : feature.blend().get(i);
                    if (function != null) color.blendEnable(true).colorBlendOp(function.colorOp()).alphaBlendOp(function.alphaOp())
                            .srcColorBlendFactor(function.sourceColor()).dstColorBlendFactor(function.destinationColor())
                            .srcAlphaBlendFactor(function.sourceAlpha()).dstAlphaBlendFactor(function.destinationAlpha());
                }
                blend.pAttachments(colors);
                depth.depthTestEnable(rasterState.depthEnabled()).depthWriteEnable(rasterState.depthWrite()).depthCompareOp(rasterState.depthOp());
                if (sky != null) depth.depthTestEnable(sky.depthTest());
            }
            var create = VkGraphicsPipelineCreateInfo.calloc(1, stack);
            create.get(0).sType$Default().flags(PipelineStatistics.CREATE_FLAGS).pNext(rendering.address()).pStages(stages).pVertexInputState(meshes == null ? input : null)
                    .pInputAssemblyState(meshes == null ? assembly : null).pViewportState(viewport).pRasterizationState(raster)
                    .pMultisampleState(multisample).pColorBlendState(blend).pDepthStencilState(rasterState == null ? null : depth)
                    .layout(graphics.layout).basePipelineIndex(-1);
            if (dynamicViewport) create.get(0).pDynamicState(VkPipelineDynamicStateCreateInfo.calloc(stack).sType$Default()
                    .pDynamicStates(stack.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR)));
            handle.put(0, VK_NULL_HANDLE);
            long start = System.nanoTime();
            int result = vkCreateGraphicsPipelines(device, PipelineStore.handle(device), create, null, handle);
            PipelineStore.took(System.nanoTime() - start);
            graphics.pipeline = handle.get(0);
            check(result, "create pack graphics pipeline");
        }
    }

    private static long shaderModule(VkDevice device, byte[] bytes) {
        var binary = MemoryUtil.memAlloc(bytes.length).put(bytes).flip();
        try (var stack = MemoryStack.stackPush()) {
            var handle = stack.mallocLong(1);
            check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(binary), null, handle), "create prepare shader module");
            return handle.get(0);
        } finally { MemoryUtil.memFree(binary); }
    }

    private static String identity(Object value) { return Integer.toUnsignedString(System.identityHashCode(value), 16); }
    private static void check(int result, String action) { require(result == VK_SUCCESS, action + " returned Vulkan result " + result); }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }

    static void hostBarrier(VkCommandBuffer commands, VulkanGpuBuffer buffer) {
        try (var stack = MemoryStack.stackPush()) {
            var barrier = VkBufferMemoryBarrier.calloc(1, stack);
            barrier.get(0).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .buffer(buffer.vkBuffer()).size(buffer.size());
            vkCmdPipelineBarrier(commands, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, null, barrier, null);
        }
    }
}
