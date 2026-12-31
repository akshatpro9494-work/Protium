package dev.unifiedrenderer.game;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature;
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct;
import dev.unifiedrenderer.integration.GraphicsStorageFeatures.Feature;
import dev.unifiedrenderer.integration.GraphicsStorageFeatures.Group;
import org.lwjgl.system.Struct;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** How the game is told what the device it makes must be able to do. See {@link Gpu}. */
public final class DeviceSetup {
    private DeviceSetup() {}

    public static Set<FeatureSet> with(Set<FeatureSet> original, List<Group> more) {
        if (more.isEmpty()) return original;
        var result = new LinkedHashSet<>(original);
        for (var group : more) result.add(new FeatureSet("Protium " + group.name(), group.extensions(), group.features().stream().map(DeviceSetup::game).collect(Collectors.toUnmodifiableSet())));
        return Collections.unmodifiableSet(result);
    }

    public static Set<Feature> features(FeatureSet enabled) { return enabled.features().stream().map(DeviceSetup::ours).collect(Collectors.toUnmodifiableSet()); }

    @SuppressWarnings("unchecked")
    private static VulkanFeature game(Feature feature) {
        var struct = feature.struct() == VkPhysicalDeviceFeatures.class ? VulkanFeatureSets.VK10_FEATURES_STRUCT
                : feature.struct() == VkPhysicalDeviceVulkan12Features.class ? VulkanFeatureSets.VK12_FEATURES_STRUCT
                : new VulkanPNextStruct((Class<? extends Struct>) feature.struct());
        return new VulkanFeature(struct, feature.name());
    }

    private static Feature ours(VulkanFeature feature) {
        return new Feature(feature.struct().equals(VulkanFeatureSets.VK10_FEATURES_STRUCT) ? VkPhysicalDeviceFeatures.class : feature.struct().pNextStructClass(), feature.name());
    }
}
