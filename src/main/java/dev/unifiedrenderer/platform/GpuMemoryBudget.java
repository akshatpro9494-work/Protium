package dev.unifiedrenderer.platform;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.vma.VmaBudget;
import org.lwjgl.util.vma.VmaTotalStatistics;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryBudgetPropertiesEXT;
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties2;

import static org.lwjgl.util.vma.Vma.vmaCalculateStatistics;
import static org.lwjgl.util.vma.Vma.vmaGetHeapBudgets;
import static org.lwjgl.vulkan.VK10.VK_MAX_MEMORY_HEAPS;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT;
import static org.lwjgl.vulkan.VK11.vkGetPhysicalDeviceMemoryProperties2;

/** Memory of this process on the card, or outside it, as the driver reports it. Needs VK_EXT_memory_budget on the physical device. */
public record GpuMemoryBudget(long usedBytes, long budgetBytes) {
    public static GpuMemoryBudget read(VkPhysicalDevice device) { return read(device, true); }

    /** Memory of the computer that the GPU can reach. */
    public static GpuMemoryBudget outside(VkPhysicalDevice device) { return read(device, false); }

    private static GpuMemoryBudget read(VkPhysicalDevice device, boolean onCard) {
        try (var stack = MemoryStack.stackPush()) {
            var budget = VkPhysicalDeviceMemoryBudgetPropertiesEXT.calloc(stack).sType$Default();
            var memory = VkPhysicalDeviceMemoryProperties2.calloc(stack).sType$Default().pNext(budget.address());
            vkGetPhysicalDeviceMemoryProperties2(device, memory);
            long used = 0, available = 0;
            var properties = memory.memoryProperties();
            for (int i = 0; i < properties.memoryHeapCount(); i++) {
                if ((properties.memoryHeaps(i).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0 != onCard) continue;
                used += budget.heapUsage(i);
                available += budget.heapBudget(i);
            }
            return new GpuMemoryBudget(used, available);
        }
    }

    /** Free bytes inside the blocks that the allocator holds on the card. {@link #read} counts them as used. Cheap. */
    public static long idle(VkPhysicalDevice device, long allocator) {
        try (var stack = MemoryStack.stackPush()) {
            var memory = VkPhysicalDeviceMemoryProperties2.calloc(stack).sType$Default();
            vkGetPhysicalDeviceMemoryProperties2(device, memory);
            var budgets = VmaBudget.calloc(VK_MAX_MEMORY_HEAPS, stack);
            vmaGetHeapBudgets(allocator, budgets);
            long idle = 0;
            var properties = memory.memoryProperties();
            for (int i = 0; i < properties.memoryHeapCount(); i++) {
                if ((properties.memoryHeaps(i).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) == 0) continue;
                var heap = budgets.get(i).statistics();
                idle += heap.blockBytes() - heap.allocationBytes();
            }
            return idle;
        }
    }

    /**
     * What is really in use. An allocator takes memory in blocks of up to 256 MB and keeps some of them, so {@link #read}
     * jumps by that much. Walks every allocation: for tests only.
     */
    public static long inUse(VkPhysicalDevice device, long allocator) {
        long used = read(device).usedBytes();
        try (var stack = MemoryStack.stackPush()) {
            var memory = VkPhysicalDeviceMemoryProperties2.calloc(stack).sType$Default();
            vkGetPhysicalDeviceMemoryProperties2(device, memory);
            var statistics = VmaTotalStatistics.calloc(stack);
            vmaCalculateStatistics(allocator, statistics);
            var properties = memory.memoryProperties();
            for (int i = 0; i < properties.memoryHeapCount(); i++) {
                if ((properties.memoryHeaps(i).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) == 0) continue;
                var heap = statistics.memoryHeap(i).statistics();
                used -= heap.blockBytes() - heap.allocationBytes();
            }
        }
        return used;
    }
}
