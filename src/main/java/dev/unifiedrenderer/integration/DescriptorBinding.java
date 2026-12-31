package dev.unifiedrenderer.integration;

import org.lwjgl.vulkan.VkCommandBuffer;

/** A graphics descriptor set with everything needed to bind it. Valid for the frame it was requested in. */
interface DescriptorBinding {
    /** Layout every set of the same binding plan and owner is compatible with; used to create the pipeline. */
    long layout();
    void bind(VkCommandBuffer commands, long pipelineLayout);
}
