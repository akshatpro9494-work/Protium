package dev.unifiedrenderer.integration.rays;

import com.mojang.renderpearl.backend.vulkan.Destroyable;
import dev.unifiedrenderer.platform.VulkanDiagnostics;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkBufferDeviceAddressInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkMemoryAllocateFlagsInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK12.*;

/** Memory that a shader and the ray tracing cores find by its address, which the game's own buffers do not allow. */
final class RayBuffer implements Destroyable {
    private static final int USAGE = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT
            | VK_BUFFER_USAGE_SHADER_DEVICE_ADDRESS_BIT | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_STORAGE_BIT_KHR
            | VK_BUFFER_USAGE_ACCELERATION_STRUCTURE_BUILD_INPUT_READ_ONLY_BIT_KHR;

    final long handle, bytes, address;
    private final VkDevice device;
    private final long memory;
    /** Null for memory that only the card reaches. */
    private final ByteBuffer mapped;

    RayBuffer(VkDevice device, long bytes, boolean written) {
        this.device = device;
        this.bytes = bytes;
        long buffer = 0, allocated = 0;
        try (var stack = MemoryStack.stackPush()) {
            var result = stack.mallocLong(1);
            VulkanDiagnostics.check(vkCreateBuffer(device, VkBufferCreateInfo.calloc(stack).sType$Default().size(bytes).usage(USAGE)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, result), "create a buffer for ray tracing");
            buffer = result.get(0);
            var needs = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(device, buffer, needs);
            var flags = VkMemoryAllocateFlagsInfo.calloc(stack).sType$Default().flags(VK_MEMORY_ALLOCATE_DEVICE_ADDRESS_BIT);
            int kind = written ? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT;
            VulkanDiagnostics.check(vkAllocateMemory(device, VkMemoryAllocateInfo.calloc(stack).sType$Default().pNext(flags.address())
                    .allocationSize(needs.size()).memoryTypeIndex(type(device, needs.memoryTypeBits(), kind, stack)), null, result), "find memory for ray tracing");
            allocated = result.get(0);
            VulkanDiagnostics.check(vkBindBufferMemory(device, buffer, allocated, 0), "bind memory for ray tracing");
            address = vkGetBufferDeviceAddress(device, VkBufferDeviceAddressInfo.calloc(stack).sType$Default().buffer(buffer));
            if (written) {
                var pointer = stack.mallocPointer(1);
                VulkanDiagnostics.check(vkMapMemory(device, allocated, 0, VK_WHOLE_SIZE, 0, pointer), "map memory for ray tracing");
                mapped = MemoryUtil.memByteBuffer(pointer.get(0), Math.toIntExact(bytes)).order(ByteOrder.LITTLE_ENDIAN);
            } else mapped = null;
        } catch (RuntimeException | LinkageError failure) {
            vkDestroyBuffer(device, buffer, null);
            vkFreeMemory(device, allocated, null);
            throw failure;
        }
        handle = buffer;
        memory = allocated;
    }

    private static int type(VkDevice device, int allowed, int wanted, MemoryStack stack) {
        var types = VkPhysicalDeviceMemoryProperties.calloc(stack);
        vkGetPhysicalDeviceMemoryProperties(device.getPhysicalDevice(), types);
        for (int i = 0; i < types.memoryTypeCount(); i++)
            if ((allowed & 1 << i) != 0 && (types.memoryTypes(i).propertyFlags() & wanted) == wanted) return i;
        throw new IllegalStateException("No memory for ray tracing");
    }

    /** What the CPU writes or reads, from {@code offset} on. */
    ByteBuffer data(long offset, long length) {
        return mapped.slice(Math.toIntExact(offset), Math.toIntExact(length)).order(ByteOrder.LITTLE_ENDIAN);
    }

    @Override public void destroy() {
        vkDestroyBuffer(device, handle, null);
        vkFreeMemory(device, memory, null);
    }
}
