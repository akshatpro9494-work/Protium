package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.unifiedrenderer.platform.VulkanDiagnostics;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkExternalMemoryBufferCreateInfo;
import org.lwjgl.vulkan.VkImportMemoryHostPointerInfoEXT;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryHostPointerPropertiesEXT;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties;

import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.vulkan.EXTExternalMemoryHost.*;
import static org.lwjgl.vulkan.VK11.*;

/**
 * A buffer in memory that this process already has. Memory that the driver takes itself is made ready with the next frame,
 * which then waits up to 100 ms for it; this is ready before the driver sees it. May be made on any thread, and is only for
 * the GPU to read and write.
 */
final class HostPage extends VulkanGpuBuffer {
    /** Windows gives out and pins memory in pages of this size, and so does the driver. */
    private static final long ALIGNMENT = 4096;

    private record Parts(long buffer, long memory, long bytes) {}

    private static final AtomicLong held = new AtomicLong();

    private final VulkanDevice device;
    private final Parts parts;
    private boolean closed;

    private HostPage(VulkanDevice device, Parts parts, int usage, long bytes) {
        super(parts.buffer, usage, bytes);
        this.device = device;
        this.parts = parts;
        held.addAndGet(bytes);
    }

    /** Bytes of all these buffers. */
    static long held() { return held.get(); }

    /** Where the CPU finds the content. Whoever uses it has to know that the GPU is done with it. */
    long address() { return parts.bytes; }

    static boolean possible(VulkanDevice device) { return device.vkDevice().getCapabilities().VK_EXT_external_memory_host; }

    static HostPage create(VulkanDevice device, int usage, long bytes) {
        var vk = device.vkDevice();
        long all = Math.ceilDiv(bytes, ALIGNMENT) * ALIGNMENT, data = MemoryUtil.nmemAlignedAllocChecked(ALIGNMENT, all), buffer = 0, memory = 0;
        try (var stack = MemoryStack.stackPush()) {
            // Touches every page, so that Windows hands them out here.
            MemoryUtil.memSet(data, 0, all);
            var result = stack.mallocLong(1);
            var kind = VkExternalMemoryBufferCreateInfo.calloc(stack).sType$Default().handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_HOST_ALLOCATION_BIT_EXT);
            VulkanDiagnostics.check(vkCreateBuffer(vk, VkBufferCreateInfo.calloc(stack).sType$Default().pNext(kind.address()).size(bytes)
                    .usage(VulkanConst.bufferUsageToVk(usage)).sharingMode(VK_SHARING_MODE_EXCLUSIVE), null, result), "create a buffer in the computer's memory");
            buffer = result.get(0);
            var needs = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(vk, buffer, needs);
            if (needs.size() > all) throw new IllegalStateException("The buffer needs " + needs.size() + " bytes, not " + all);
            var pointer = VkMemoryHostPointerPropertiesEXT.calloc(stack).sType$Default();
            VulkanDiagnostics.check(vkGetMemoryHostPointerPropertiesEXT(vk, VK_EXTERNAL_MEMORY_HANDLE_TYPE_HOST_ALLOCATION_BIT_EXT, data, pointer), "ask for the kind of memory");
            var source = VkImportMemoryHostPointerInfoEXT.calloc(stack).sType$Default().handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_HOST_ALLOCATION_BIT_EXT).pHostPointer(data);
            VulkanDiagnostics.check(vkAllocateMemory(vk, VkMemoryAllocateInfo.calloc(stack).sType$Default().pNext(source.address()).allocationSize(all)
                    .memoryTypeIndex(type(vk, needs.memoryTypeBits() & pointer.memoryTypeBits(), stack)), null, result), "import the computer's memory");
            memory = result.get(0);
            VulkanDiagnostics.check(vkBindBufferMemory(vk, buffer, memory, 0), "bind the computer's memory");
            return new HostPage(device, new Parts(buffer, memory, data), usage, bytes);
        } catch (Throwable failure) {
            destroy(vk, new Parts(buffer, memory, data));
            throw failure;
        }
    }

    private static int type(VkDevice device, int allowed, MemoryStack stack) {
        var types = VkPhysicalDeviceMemoryProperties.calloc(stack);
        vkGetPhysicalDeviceMemoryProperties(device.getPhysicalDevice(), types);
        for (int i = 0; i < types.memoryTypeCount(); i++)
            if ((allowed & 1 << i) != 0 && (types.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) == 0) return i;
        throw new IllegalStateException("The driver does not take the computer's memory");
    }

    private static void destroy(VkDevice device, Parts parts) {
        vkDestroyBuffer(device, parts.buffer, null);
        vkFreeMemory(device, parts.memory, null);
        MemoryUtil.nmemAlignedFree(parts.bytes);
    }

    @Override public boolean isClosed() { return closed; }

    @Override public void close() {
        if (closed) return;
        closed = true;
        device.createCommandEncoder().queueForDestroy(this);
    }

    @Override public void destroy() {
        destroy(device.vkDevice(), parts);
        held.addAndGet(-size());
    }

    @Override public GpuBufferSlice.MappedView map(long offset, long length, boolean read, boolean write) { throw new UnsupportedOperationException("Only the GPU uses this buffer"); }
}
