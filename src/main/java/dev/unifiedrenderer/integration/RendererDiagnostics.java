package dev.unifiedrenderer.integration;

import java.util.Set;
import dev.unifiedrenderer.game.Gpu;
import com.mojang.renderpearl.api.device.DeviceInfo;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import dev.unifiedrenderer.platform.VulkanDiagnostics;
import dev.unifiedrenderer.shader.runtime.TracedReflections;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

/**
 * Read-only evidence from the game-owned device. No optional features are enabled,
 * no device or queue is created, and no render state is changed by this class.
 */
public final class RendererDiagnostics {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    private static volatile DeviceCapture capture;
    private static volatile GpuDevice activeFrontend;
    /** The name of a card that this mod is not made for. */
    private static volatile String foreignCard;

    private RendererDiagnostics() {}

    public static void captureGameDevice(VulkanDevice device, VulkanPhysicalDevice physicalDevice,
                                         Set<String> enabledExtensions, Set<GraphicsStorageFeatures.Feature> enabledFeatures) {
        VulkanDiagnostics.Snapshot card = null;
        try { card = VulkanDiagnostics.query(physicalDevice.vkPhysicalDevice()); }
        catch (RuntimeException | LinkageError failure) { LOGGER.warn("The graphics card does not say what it is", failure); }
        foreignCard = card == null ? "an unknown card" : card.rtx() ? null : card.name();
        if (foreignCard != null) {
            capture = null;
            return;
        }
        var graphicsStorage = GraphicsStorageFeatures.verifyEnabled(enabledExtensions, enabledFeatures);
        // What the card can do and what the game switched on are different facts.
        String physicalReport = card.report();
        List<String> extensions = enabledExtensions.stream().sorted().toList();
        List<String> features = enabledFeatures.stream()
                .map(feature -> feature.struct().getSimpleName() + "." + feature.name())
                .sorted().toList();
        capture = new DeviceCapture(device, device.vkDevice(), device.getDeviceInfo(), extensions, features, physicalReport,graphicsStorage);
    }

    public static void rendererInitialized(GpuDevice device) {
        DeviceInfo info = device.getDeviceInfo();
        LOGGER.info("Active game renderer: backend={}, GPU={}, vendor={}, driver={}, deviceType={}",
                info.backendName(), info.name(), info.vendorName(), info.driverInfo(), info.type());
        LOGGER.info("Protium mode={}, ray tracing cores for reflections={}", RenderMode.CURRENT, TracedReflections.active());

        DeviceCapture evidence = capture;
        if (evidence != null && evidence.deviceInfo().equals(info)) {
            activeFrontend = device;
            LOGGER.debug("The game's Vulkan device: extensions={}",
                    evidence.enabledExtensions());
            LOGGER.debug("Game Vulkan enabled feature booleans={}", evidence.enabledFeatures());
            LOGGER.debug("Game Vulkan graphics storage features requested={}, vertexPipelineStoresAndAtomics={}, fragmentStoresAndAtomics={}",
                    evidence.graphicsStorage().requested(),evidence.graphicsStorage().vertexPipelineStoresAndAtomics(),evidence.graphicsStorage().fragmentStoresAndAtomics());
            LOGGER.debug("Physical Vulkan support, separate from enabled features:\n{}", evidence.physicalReport());
        } else {
            activeFrontend = null;
            capture = null;
            LiveWorldRenderer.withoutVulkan();
            if (RenderMode.CURRENT != RenderMode.OFF) LOGGER.warn(whyOff());
        }
    }

    /** False while the game draws with OpenGL, where this mod leaves everything to the game. */
    public static boolean vulkan() { return activeFrontend != null; }

    /** For the player: why this mod draws nothing in this start. */
    public static String whyOff() {
        return foreignCard != null ? "Protium needs an NVIDIA RTX graphics card with NVIDIA's own driver and stays off on " + foreignCard + "."
                : "Minecraft runs on OpenGL, so Protium is off. It needs an NVIDIA RTX graphics card with a current driver, and Vulkan or Default as the graphics API in the video settings.";
    }

    /** Borrow only within the active game lifecycle, on its render thread; never close or submit it. */
    public static VulkanDevice borrowedVulkanDevice() {
        RenderSystem.assertOnRenderThread();
        DeviceCapture evidence=capture;
        if(evidence==null || activeFrontend==null || RenderSystem.tryGetDevice()!=activeFrontend)
            throw new IllegalStateException("No current matching game-owned Vulkan device");
        if(Gpu.vulkan(activeFrontend.createCommandEncoder())!=evidence.backend().createCommandEncoder())
            throw new IllegalStateException("Captured Vulkan backend does not own the current shared encoder");
        return evidence.backend();
    }

    /** Enabled bits captured from this same successful game device creation, never a physical-support query. */
    public static GraphicsStorageFeatures.State graphicsStorageFeatures() {
        borrowedVulkanDevice();
        return capture.graphicsStorage();
    }
    public static void rendererShuttingDown() {
        // Minecraft owns all captured resources. Drop borrowed handles before its close path.
        activeFrontend = null;
        capture = null;
    }

    private record DeviceCapture(VulkanDevice backend, VkDevice borrowedDevice, DeviceInfo deviceInfo,
                                 List<String> enabledExtensions, List<String> enabledFeatures,
                                 String physicalReport,GraphicsStorageFeatures.State graphicsStorage) {}
}
