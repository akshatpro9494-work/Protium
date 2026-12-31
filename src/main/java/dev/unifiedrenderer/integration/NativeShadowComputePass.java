package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.unifiedrenderer.compiler.ComputeShaderTranslator;
import dev.unifiedrenderer.shader.runtime.PackShadowComputeProgram;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorImageInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkMemoryBarrier;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceDriverProperties;
import org.lwjgl.vulkan.VkPhysicalDevicePushDescriptorPropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.unifiedrenderer.shader.runtime.PackShadowComputeProgram.LIGHT_A;
import static dev.unifiedrenderer.shader.runtime.PackShadowComputeProgram.LIGHT_B;
import static dev.unifiedrenderer.shader.runtime.PackShadowComputeProgram.VOXEL;
import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceProperties2;
import static org.lwjgl.vulkan.VK12.VK_DRIVER_ID_NVIDIA_PROPRIETARY;

/** Records the translated pack program on the game queue with the exact three light-volume images. */
final class NativeShadowComputePass implements Destroyable {
    private final com.mojang.renderpearl.api.device.GpuDevice frontend = RenderSystem.getDevice();
    private final com.mojang.renderpearl.backend.vulkan.VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final org.lwjgl.vulkan.VkDevice device = backend.vkDevice();
    private final List<GpuBuffer> buffers = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();
    private NativeStorageImages images;
    private final List<VulkanGpuBuffer> fullReadbacks = new ArrayList<>();
    private NativeStorageImages.Box volume;
    private NativeStorageImages.Image voxel, first, second;
    private NativeGraphicsDescriptors.ImageResource noise;
        private record Pipeline(long descriptorLayout, long layout, long handle) {}
    private EarlyPipeline<Pipeline> pipeline;
    private long nearest, linear;
    private GpuFence fence;
    /** A small part of the light volume in the middle of the fixture. */
    private static final NativeStorageImages.Box BOX = new NativeStorageImages.Box(186, 88, 191, 13, 13, 13);
    static final int LIVE_FRAME_COUNT = 4;
    private boolean retired, destroyed;

    /** @param noise the pack's noise texture, for programs that read it */
    void initializeFromRaster(PackShadowComputeProgram.Compiled program, PackStorageResources storage,
                              NativeGraphicsDescriptors.ImageResource noise, Map<String, Object> report) {
        this.noise = noise;
        initializeDevice(program, report);
        for (var entry : program.images().entrySet())
            require(entry.getValue().equals(storage.plan().images().get(entry.getKey())),
                    "Shadow raster and shadowcomp disagree on " + entry.getKey());
        images = storage.imageOwner();
        voxel = storage.imagesByName().get(VOXEL);
        first = storage.imagesByName().get(LIGHT_A);
        second = storage.imagesByName().get(LIGHT_B);
        initializeBindings(program, report);
    }

    private void initializeDevice(PackShadowComputeProgram.Compiled program, Map<String, Object> report) {
        RenderSystem.assertOnRenderThread();
        var info = frontend.getDeviceInfo();
        require(info.backendName().equals("Vulkan") && info.name().contains("NVIDIA")
                && Gpu.vulkan(frontend.createCommandEncoder()) == encoder && !Gpu.inPass(frontend.createCommandEncoder()) && device.getCapabilities().VK_KHR_push_descriptor,
                "Shadow compute requires the game-owned native NVIDIA Vulkan encoder");
        validateLimits(program, report);
        report.put("backend", info.backendName());
        report.put("gpu", info.name());
        report.put("sharedGameEncoder", true);
    }

    private void initializeBindings(PackShadowComputeProgram.Compiled program, Map<String, Object> report) {
        require((first.formatFeatureFlags() & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT) != 0
                && (second.formatFeatureFlags() & VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT) != 0,
                "The native light volume does not support the measured linear sampler");
        volume = new NativeStorageImages.Box(0, 0, 0, voxel.spec().width(), voxel.spec().height(), voxel.spec().depth());
        report.put("storageAllocationBytes", images.chargedAllocationBytes());
        nearest = sampler(VK_FILTER_NEAREST);
        linear = sampler(VK_FILTER_LINEAR);
        pipeline = new EarlyPipeline<>("shadowcomp", () -> createPipeline(program), made -> {
            vkDestroyPipeline(device, made.handle(), null);
            vkDestroyPipelineLayout(device, made.layout(), null);
            vkDestroyDescriptorSetLayout(device, made.descriptorLayout(), null);
        }).prepare();
    }

    /** Whether the first dispatch would not wait for the driver. */
    boolean ready() { return pipeline.settled(); }

    void recordRasterFrame(PackShadowComputeProgram.Compiled program, byte[] uniformBytes) {
        require(fullReadbacks.size() < LIVE_FRAME_COUNT && fence == null,
                "Expected consecutive live shadow raster frames");
        long voxelBytes = volume.bytes(voxel.spec().format());
        long lightBytes = volume.bytes(first.spec().format());
        var capture = nativeBuffer(frontend.createBuffer(() -> "Full live shadowcomp frame readback",
                GpuBuffer.USAGE_COPY_DST | GpuBuffer.USAGE_MAP_READ, voxelBytes + 2 * lightBytes));
        var uniform = initializedBuffer("Live raster shadowcomp uniforms", GpuBuffer.USAGE_UNIFORM, uniformBytes);
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            images.copyRegionToBuffer(commands, voxel, volume, capture.vkBuffer(), 0, capture.size());
            images.prepareCompute(commands, first);
            images.prepareCompute(commands, second);
            dispatch(commands, program, uniform);
            images.copyRegionToBuffer(commands, first, volume, capture.vkBuffer(), voxelBytes, capture.size());
            images.copyRegionToBuffer(commands, second, volume, capture.vkBuffer(), voxelBytes + lightBytes, capture.size());
            int consumers = VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            images.prepareGraphics(commands, first, consumers);
            images.prepareGraphics(commands, second, consumers);
            hostReadBarrier(commands, stack);
            images.append(commands);
        } catch (RuntimeException | LinkageError | AssertionError failure) {
            images.abortRecording();
            throw failure;
        }
        fullReadbacks.add(capture);
        if (fullReadbacks.size() == LIVE_FRAME_COUNT) fence = frontend.createCommandEncoder().createFence();
    }

    void recordConnectedFrame(FrameMemory memory, PackShadowComputeProgram.Compiled program, byte[] uniformBytes) {
        require(images != null && !retired, "Shadow compute needs the frame's raster storage");
        var uniform = memory.uniform(uniformBytes);
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try {
            images.prepareCompute(commands, voxel);
            images.prepareCompute(commands, first);
            images.prepareCompute(commands, second);
            dispatch(commands, program, uniform.handle(), uniform.offset());
            int consumers = VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
            images.prepareGraphics(commands, first, consumers);
            images.prepareGraphics(commands, second, consumers);
            images.append(commands);
        } catch (RuntimeException | LinkageError | AssertionError failure) {
            images.abortRecording();
            throw failure;
        }
    }

    boolean rasterCaptureComplete() { return fence != null && fence.awaitCompletion(0); }

    Map<String, String> connectedImages() {
        require(images != null && !retired, "Expected connected shadow compute");
        return Map.of(VOXEL, Long.toUnsignedString(voxel.imageHandle(), 16), LIGHT_A,
                Long.toUnsignedString(first.imageHandle(), 16), LIGHT_B, Long.toUnsignedString(second.imageHandle(), 16));
    }

    List<Map<String, String>> writeFullRasterReadbacks(java.nio.file.Path directory) throws java.io.IOException {
        require(rasterCaptureComplete() && fullReadbacks.size() == LIVE_FRAME_COUNT, "Full live frames are not ready");
        int voxelBytes = Math.toIntExact(volume.bytes(voxel.spec().format()));
        int lightBytes = Math.toIntExact(volume.bytes(first.spec().format()));
        var hashes = new ArrayList<Map<String, String>>();
        for (var capture : fullReadbacks) {
            try (var mapping = capture.map(true, false)) {
                var bytes = mapping.data();
                int frame = hashes.size();
                hashes.add(Map.of("voxel", writeVolume(directory, "voxel", frame, bytes.slice(0, voxelBytes)),
                        "first", writeVolume(directory, "first", frame, bytes.slice(voxelBytes, lightBytes)),
                        "second", writeVolume(directory, "second", frame, bytes.slice(voxelBytes + lightBytes, lightBytes)),
                        "voxelTile", tileHash(bytes, 0, 2), "firstTile", tileHash(bytes, voxelBytes, 8),
                        "secondTile", tileHash(bytes, voxelBytes + lightBytes, 8)));
            }
        }
        return List.copyOf(hashes);
    }

    private static String writeVolume(java.nio.file.Path directory, String name, int frame, ByteBuffer bytes)
            throws java.io.IOException {
        var path = directory.resolve("full-shadowcomp-" + name + "-" + frame + ".bin");
        String digest = hash(bytes.duplicate());
        try (var file = java.nio.channels.FileChannel.open(path, java.nio.file.StandardOpenOption.CREATE_NEW,
                java.nio.file.StandardOpenOption.WRITE)) {
            while (bytes.hasRemaining()) file.write(bytes);
        }
        return digest;
    }

    private String tileHash(ByteBuffer bytes, int base, int texelBytes) {
        var tile = ByteBuffer.allocate(BOX.width() * BOX.height() * BOX.depth() * texelBytes);
        for (int z = BOX.z(); z < BOX.z() + BOX.depth(); z++)
            for (int y = BOX.y(); y < BOX.y() + BOX.height(); y++) {
                int offset = base + ((z * volume.height() + y) * volume.width() + BOX.x()) * texelBytes;
                tile.put(bytes.slice(offset, BOX.width() * texelBytes));
            }
        return hash(tile.flip());
    }

    private static String hash(ByteBuffer bytes) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256");
            digest.update(bytes);
            return java.util.HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }

    private NativeStorageImages.Image image(PackShadowComputeProgram.Compiled program, String name) {
        var spec = program.images().get(name);
        return images.create(new NativeStorageImages.Spec(NativeStorageImages.Format.valueOf(spec.format().name()),
                spec.width(), spec.height(), spec.depth(), spec.threeDimensional()));
    }

    private void validateLimits(PackShadowComputeProgram.Compiled program, Map<String, Object> report) {
        try (var stack = MemoryStack.stackPush()) {
            var physical = device.getPhysicalDevice();
            var driver = VkPhysicalDeviceDriverProperties.calloc(stack).sType$Default();
            var push = VkPhysicalDevicePushDescriptorPropertiesKHR.calloc(stack).sType$Default().pNext(driver.address());
            var extended = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(push.address());
            vkGetPhysicalDeviceProperties2(physical, extended);
            VkPhysicalDeviceProperties values = extended.properties();
            var limits = values.limits();
            require(values.vendorID() == 0x10de && driver.driverID() == VK_DRIVER_ID_NVIDIA_PROPRIETARY,
                    "Shadow compute requires the borrowed native NVIDIA device");
            var count = stack.ints(0);
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null);
            var families = VkQueueFamilyProperties.calloc(count.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families);
            int family = backend.graphicsQueue().queueFamilyIndex();
            require(family >= 0 && family < count.get(0) && families.get(family).queueCount() > 0
                            && (families.get(family).queueFlags() & VK_QUEUE_COMPUTE_BIT) != 0,
                    "The game's graphics queue family cannot dispatch compute");
            report.put("driverId", driver.driverID());
            report.put("queueFamilyIndex", family);
            report.put("queueFlags", families.get(family).queueFlags());
            report.put("maxPerStageResources", Integer.toUnsignedLong(limits.maxPerStageResources()));
            require(Integer.toUnsignedLong(push.maxPushDescriptors()) >= program.descriptors().size() + 1
                    && limits.maxBoundDescriptorSets() >= 1 && limits.maxUniformBufferRange() >= program.uniforms().byteSize()
                    && Integer.toUnsignedLong(limits.maxPerStageResources()) >= 7 && limits.maxPerStageDescriptorUniformBuffers() >= 1
                    && limits.maxPerStageDescriptorSampledImages() >= 4 && limits.maxPerStageDescriptorSamplers() >= 4
                    && limits.maxPerStageDescriptorStorageImages() >= 2 && limits.maxDescriptorSetUniformBuffers() >= 1
                    && limits.maxDescriptorSetSampledImages() >= 4 && limits.maxDescriptorSetSamplers() >= 4
                    && limits.maxDescriptorSetStorageImages() >= 2 && limits.maxComputeWorkGroupInvocations() >= program.localSize().x() * program.localSize().y() * program.localSize().z()
                    && limits.maxComputeWorkGroupCount(0) >= program.groups().x() && limits.maxComputeWorkGroupCount(1) >= program.groups().y()
                    && limits.maxComputeWorkGroupCount(2) >= program.groups().z() && limits.maxComputeWorkGroupSize(0) >= program.localSize().x()
                    && limits.maxComputeWorkGroupSize(1) >= program.localSize().y() && limits.maxComputeWorkGroupSize(2) >= program.localSize().z(),
                    "The game Vulkan device cannot execute the complete selected dispatch");
        }
    }

    private Pipeline createPipeline(PackShadowComputeProgram.Compiled program) {
        long descriptorLayout = 0, layout = 0, module = 0;
        boolean complete = false;
        try (var stack = MemoryStack.stackPush()) {
            var value = stack.callocLong(1);
            var bindings = VkDescriptorSetLayoutBinding.calloc(program.descriptors().size() + 1, stack);
            binding(bindings.get(0), program.uniforms().binding(), VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER);
            int i = 1;
            for (var resource : program.descriptors().values())
                binding(bindings.get(i++), resource.binding(), descriptorType(resource));
            var set = VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(bindings);
            check(vkCreateDescriptorSetLayout(device, set, null, value), "create shadowcomp descriptor layout");
            descriptorLayout = value.get(0);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default()
                    .pSetLayouts(stack.longs(descriptorLayout)), null, value), "create shadowcomp pipeline layout");
            layout = value.get(0);
            byte[] spirv = program.spirv();
            var code = MemoryUtil.memAlloc(spirv.length);
            try {
                code.put(spirv).flip();
                check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code), null, value),
                        "create selected shadowcomp shader module");
                module = value.get(0);
            } finally {
                MemoryUtil.memFree(code);
            }
            var create = VkComputePipelineCreateInfo.calloc(1, stack);
            create.get(0).sType$Default().layout(layout).stage().sType$Default()
                    .module(module).stage(VK_SHADER_STAGE_COMPUTE_BIT).pName(stack.UTF8("main"));
            check(vkCreateComputePipelines(device, PipelineStore.handle(device), create, null, value), "create selected shadowcomp pipeline");
            complete = true;
            return new Pipeline(descriptorLayout, layout, value.get(0));
        } finally {
            if (module != 0) vkDestroyShaderModule(device, module, null);
            if (!complete && layout != 0) vkDestroyPipelineLayout(device, layout, null);
            if (!complete && descriptorLayout != 0) vkDestroyDescriptorSetLayout(device, descriptorLayout, null);
        }
    }

    private static void binding(VkDescriptorSetLayoutBinding binding, int slot, int type) {
        binding.binding(slot).descriptorType(type).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
    }

    private static int descriptorType(ComputeShaderTranslator.Resource resource) {
        return resource.kind() == ComputeShaderTranslator.Kind.STORAGE_IMAGE
                ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    }

    private long sampler(int filter) {
        try (var stack = MemoryStack.stackPush()) {
            var create = VkSamplerCreateInfo.calloc(stack).sType$Default().minFilter(filter).magFilter(filter)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST).addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE).addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                    .minLod(0).maxLod(0);
            var value = stack.mallocLong(1);
            check(vkCreateSampler(device, create, null, value), "create shadowcomp sampler");
            return value.get(0);
        }
    }

    private VulkanGpuBuffer initializedBuffer(String label, int usage, byte[] bytes) {
        var nativeBytes = MemoryUtil.memAlloc(bytes.length);
        try {
            return nativeBuffer(frontend.createBuffer(() -> label, usage, nativeBytes.put(bytes).flip()));
        } finally {
            MemoryUtil.memFree(nativeBytes);
        }
    }

    private VulkanGpuBuffer nativeBuffer(GpuBuffer buffer) {
        buffers.add(buffer);
        require(buffer instanceof VulkanGpuBuffer, "Expected a game Vulkan buffer");
        return (VulkanGpuBuffer) buffer;
    }

    private static void hostReadBarrier(VkCommandBuffer commands, MemoryStack stack) {
        var barrier = VkMemoryBarrier.calloc(1, stack);
        barrier.get(0).sType$Default().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT);
        vkCmdPipelineBarrier(commands, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, barrier, null, null);
    }

    private void dispatch(VkCommandBuffer commands, PackShadowComputeProgram.Compiled program, VulkanGpuBuffer uniform) {
        dispatch(commands, program, uniform.vkBuffer(), 0);
    }

    private void dispatch(VkCommandBuffer commands, PackShadowComputeProgram.Compiled program, long uniforms, long uniformOffset) {
        try (var stack = MemoryStack.stackPush()) {
            var writes = VkWriteDescriptorSet.calloc(program.descriptors().size() + 1, stack);
            var data = VkDescriptorBufferInfo.calloc(1, stack);
            data.get(0).buffer(uniforms).offset(uniformOffset).range(program.uniforms().byteSize());
            writes.get(0).sType$Default().dstBinding(program.uniforms().binding()).descriptorCount(1)
                    .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER).pBufferInfo(data);
            int i = 1;
            for (var resource : program.descriptors().values()) {
                var dataImage = VkDescriptorImageInfo.calloc(1, stack);
                writes.get(i++).sType$Default().dstBinding(resource.binding()).descriptorCount(1)
                        .descriptorType(descriptorType(resource)).pImageInfo(dataImage);
                if (resource.name().equals(PackShadowComputeProgram.NOISE)) {
                    dataImage.get(0).sampler(noise.sampler()).imageView(noise.view()).imageLayout(noise.layout());
                    continue;
                }
                var image = switch (resource.name()) {
                    case "voxel_sampler" -> voxel;
                    case LIGHT_A, "floodfill_sampler" -> first;
                    case LIGHT_B, "floodfill_sampler_copy" -> second;
                    default -> throw new IllegalStateException("Unresolved shadowcomp resource " + resource.name());
                };
                long sampler = resource.kind() == ComputeShaderTranslator.Kind.STORAGE_IMAGE ? 0 : image == voxel ? nearest : linear;
                dataImage.get(0).sampler(sampler).imageView(image.view()).imageLayout(VK_IMAGE_LAYOUT_GENERAL);
            }
            var made = pipeline.get();
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, made.handle());
            vkCmdPushDescriptorSetKHR(commands, VK_PIPELINE_BIND_POINT_COMPUTE, made.layout(), 0, writes);
            var group = program.groups();
            vkCmdDispatch(commands, group.x(), group.y(), group.z());
        }
    }

    void retire() {
        if (retired) return;
        retired = true;
        if (fence != null) cleanup("fence", fence::close);
        cleanup("native queue", () -> encoder.queueForDestroy(this));
        for (GpuBuffer buffer : buffers) cleanup("game buffer", buffer::close);
    }

    @Override public void destroy() {
        require(retired, "Shadow compute uses the game retirement queue");
        if (destroyed) return;
        if (pipeline != null) cleanup("compute pipeline", pipeline::destroy);
        if (nearest != 0) cleanup("integer sampler", () -> vkDestroySampler(device, nearest, null));
        if (linear != 0) cleanup("light sampler", () -> vkDestroySampler(device, linear, null));
        destroyed = true;
    }

    boolean destroyed() { return destroyed; }
    List<String> errors() {
        var result = new ArrayList<>(errors);
        if (images != null) result.addAll(images.cleanupErrors());
        return List.copyOf(result);
    }

    private void cleanup(String resource, Runnable action) {
        try { action.run(); }
        catch (RuntimeException | LinkageError failure) { errors.add(resource + ": " + failure); }
    }

    private static void check(int result, String reason) {
        require(result == VK_SUCCESS, reason + ", VkResult=" + result);
    }

    private static void require(boolean condition, String reason) {
        if (!condition) throw new IllegalStateException(reason);
    }
}
