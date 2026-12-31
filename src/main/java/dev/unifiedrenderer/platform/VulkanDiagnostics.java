package dev.unifiedrenderer.platform;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import java.nio.IntBuffer;
import java.util.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static org.lwjgl.vulkan.VK12.*;
import static org.lwjgl.vulkan.VK13.*;

/** Queries physical support only. It never enables a feature or owns the game's device. */
public final class VulkanDiagnostics {
    private VulkanDiagnostics() {}

    public record Snapshot(String name, int vendorId, int driverId, String driver,
                           int apiVersion, Set<String> extensions, Map<String, Boolean> supported,
                           long deviceLocalBytes) {
        public Snapshot { extensions = Set.copyOf(extensions); supported = Map.copyOf(supported); }
        public boolean nativeNvidia() { return vendorId == 0x10de && driverId == VK_DRIVER_ID_NVIDIA_PROPRIETARY; }
        /** The cards this mod is made for and tested with. */
        public boolean rtx() { return nativeNvidia() && name.contains("RTX"); }
        public boolean supports(String feature) { return supported.getOrDefault(feature, false); }
        public String report() {
            return "device=" + name + "\nvendorId=" + vendorId + "\ndriverId=" + driverId
                + "\ndriver=" + driver + "\napi=" + VK_VERSION_MAJOR(apiVersion) + "."
                + VK_VERSION_MINOR(apiVersion) + "." + VK_VERSION_PATCH(apiVersion)
                + "\nnativeNvidia=" + nativeNvidia() + "\ndeviceLocalBytes=" + deviceLocalBytes
                + "\nphysicalSupport=" + new TreeMap<>(supported)
                + "\nNOTE: what a card can do is not what the game switched on.\n";
        }
    }

    public static String inspect(VkPhysicalDevice device) { return query(device).report(); }

    public static Snapshot query(VkPhysicalDevice device) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties base = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device, base);
            int api = base.apiVersion();
            if (Integer.compareUnsigned(api, VK_API_VERSION_1_2) < 0)
                return new Snapshot(base.deviceNameString(), base.vendorID(), 0, "Vulkan < 1.2; unsupported",
                    api, Set.of(), Map.of(), 0);

            Set<String> extensions = extensions(device, stack);
            VkPhysicalDeviceDriverProperties driver = VkPhysicalDeviceDriverProperties.calloc(stack).sType$Default();
            VkPhysicalDeviceProperties2 properties = VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(driver.address());
            vkGetPhysicalDeviceProperties2(device, properties);

            VkPhysicalDeviceVulkan12Features f12 = VkPhysicalDeviceVulkan12Features.calloc(stack).sType$Default();
            VkPhysicalDeviceVulkan13Features f13 = VkPhysicalDeviceVulkan13Features.calloc(stack).sType$Default();
            VkPhysicalDeviceMeshShaderFeaturesEXT mesh = VkPhysicalDeviceMeshShaderFeaturesEXT.calloc(stack).sType$Default();
            VkPhysicalDeviceAccelerationStructureFeaturesKHR acceleration = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack).sType$Default();
            VkPhysicalDeviceRayQueryFeaturesKHR ray = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack).sType$Default();
            long chain = 0;
            if (extensions.contains("VK_KHR_ray_query")) { ray.pNext(chain); chain = ray.address(); }
            if (extensions.contains("VK_KHR_acceleration_structure")) { acceleration.pNext(chain); chain = acceleration.address(); }
            if (extensions.contains("VK_EXT_mesh_shader")) { mesh.pNext(chain); chain = mesh.address(); }
            if (Integer.compareUnsigned(api, VK_API_VERSION_1_3) >= 0) { f13.pNext(chain); chain = f13.address(); }
            f12.pNext(chain);
            VkPhysicalDeviceFeatures2 f = VkPhysicalDeviceFeatures2.calloc(stack).sType$Default().pNext(f12.address());
            vkGetPhysicalDeviceFeatures2(device, f);
            Map<String, Boolean> flags = new TreeMap<>();
            flags.put("multiDrawIndirect", f.features().multiDrawIndirect());
            flags.put("drawIndirectCount", f12.drawIndirectCount());
            flags.put("bufferDeviceAddress", f12.bufferDeviceAddress());
            flags.put("timelineSemaphore", f12.timelineSemaphore());
            flags.put("synchronization2Core13", f13.synchronization2());
            flags.put("runtimeDescriptorArray", f12.runtimeDescriptorArray());
            flags.put("descriptorBindingPartiallyBound", f12.descriptorBindingPartiallyBound());
            flags.put("sampledImageNonUniformIndexing", f12.shaderSampledImageArrayNonUniformIndexing());
            flags.put("meshShader", mesh.meshShader());
            flags.put("taskShader", mesh.taskShader());
            flags.put("accelerationStructure", acceleration.accelerationStructure());
            flags.put("rayQuery", ray.rayQuery());
            flags.put("memoryBudgetExtension", extensions.contains("VK_EXT_memory_budget"));
            VkPhysicalDeviceMemoryProperties memory = VkPhysicalDeviceMemoryProperties.calloc(stack);
            vkGetPhysicalDeviceMemoryProperties(device, memory);
            long localBytes = 0;
            for (int i = 0; i < memory.memoryHeapCount(); i++)
                if ((memory.memoryHeaps(i).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0)
                    localBytes = Math.addExact(localBytes, memory.memoryHeaps(i).size());
            return new Snapshot(base.deviceNameString(), base.vendorID(), driver.driverID(),
                driver.driverNameString() + " " + driver.driverInfoString(), api, extensions, flags, localBytes);
        }
    }

    public static boolean supports(VkPhysicalDevice device, String extension) {
        try (MemoryStack stack = MemoryStack.stackPush()) { return extensions(device, stack).contains(extension); }
    }

    private static Set<String> extensions(VkPhysicalDevice device, MemoryStack stack) {
        IntBuffer count = stack.ints(0);
        for (int attempt = 0; attempt < 4; attempt++) {
            check(vkEnumerateDeviceExtensionProperties(device, (String) null, count, null), "count device extensions");
            // NVIDIA advertises hundreds of extensions; this does not fit LWJGL's small thread stack.
            try (VkExtensionProperties.Buffer values = VkExtensionProperties.calloc(count.get(0))) {
                int result = vkEnumerateDeviceExtensionProperties(device, (String) null, count, values);
                if (result == VK_INCOMPLETE) continue;
                check(result, "enumerate device extensions");
                Set<String> names = new TreeSet<>();
                for (int i = 0; i < count.get(0); i++) names.add(values.get(i).extensionNameString());
                return names;
            }
        }
        throw new IllegalStateException("Vulkan extension list changed repeatedly; retry initialization.");
    }

    public static void check(int result, String operation) {
        if (result != VK_SUCCESS) throw new IllegalStateException(operation + " failed: VkResult=" + result);
    }

}
