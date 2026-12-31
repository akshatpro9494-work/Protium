package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.integration.plain.PlainTerrain;
import dev.unifiedrenderer.profiling.FrameTimeline;
import dev.unifiedrenderer.shader.runtime.TracedReflections;
import org.lwjgl.vulkan.EXTExternalMemoryHost;
import org.lwjgl.vulkan.EXTMeshShader;
import org.lwjgl.vulkan.KHRAccelerationStructure;
import org.lwjgl.vulkan.KHRDeferredHostOperations;
import org.lwjgl.vulkan.KHRDynamicRendering;
import org.lwjgl.vulkan.KHRPipelineExecutableProperties;
import org.lwjgl.vulkan.KHRPushDescriptor;
import org.lwjgl.vulkan.KHRRayQuery;
import org.lwjgl.vulkan.KHRShaderTerminateInvocation;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceDynamicRenderingFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceMeshShaderFeaturesEXT;
import org.lwjgl.vulkan.VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceShaderTerminateInvocationFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** What the pack programs and our draws need of the one device that the game selects and creates; no device is created here. */
public final class GraphicsStorageFeatures {
    public static final String PROPERTY = "unifiedrenderer.graphicsStorageFeatures";
    private static final boolean REQUESTED = RenderMode.feature(PROPERTY);
    private static final boolean WATER = RenderMode.feature("unifiedrenderer.persistentOverworldWater");

    /** A feature by the structure that switches it on and its name there. */
    public record Feature(Class<?> struct, String name) {}

    /** Features and extensions that only help together. */
    public record Group(String name, Set<String> extensions, Set<Feature> features) {
        public Group {
            extensions = Set.copyOf(extensions);
            features = Set.copyOf(features);
        }
        boolean in(Set<String> extensions, Set<Feature> features) { return extensions.containsAll(this.extensions) && features.containsAll(this.features); }
    }

    static final Feature VERTEX = core("vertexPipelineStoresAndAtomics"), FRAGMENT = core("fragmentStoresAndAtomics"), INDEPENDENT_BLEND = core("independentBlend"),
            /** Ends a discarded pixel at once, as OpenGL does. */
            DISCARD = new Feature(VkPhysicalDeviceShaderTerminateInvocationFeatures.class, "shaderTerminateInvocation");
    private static final Group
            /** How our own passes begin, and how they hand over their resources. Not every version of the game uses these itself. */
            PASSES = new Group("own passes", Set.of(KHRDynamicRendering.VK_KHR_DYNAMIC_RENDERING_EXTENSION_NAME, KHRPushDescriptor.VK_KHR_PUSH_DESCRIPTOR_EXTENSION_NAME),
                    Set.of(new Feature(VkPhysicalDeviceDynamicRenderingFeatures.class, "dynamicRendering"))),
            PROGRAMS = new Group("pack program prerequisites", Set.of(KHRShaderTerminateInvocation.VK_KHR_SHADER_TERMINATE_INVOCATION_EXTENSION_NAME), Set.of(VERTEX, FRAGMENT, DISCARD)),
            WATER_BLENDING = new Group("water blending", Set.of(), Set.of(INDEPENDENT_BLEND)),
            /** Terrain is drawn by task and mesh shaders: {@link TerrainMeshes}. */
            MESHES = new Group("mesh shaders", Set.of(EXTMeshShader.VK_EXT_MESH_SHADER_EXTENSION_NAME), Set.of(mesh("meshShader"), mesh("taskShader"))),
            MESH_STATISTICS = new Group("mesh shader statistics", Set.of(), Set.of(mesh("meshShaderQueries"))),
            /** Only for measurements: {@link DrawStatistics}. */
            STATISTICS = new Group("draw statistics", Set.of(), Set.of(core("pipelineStatisticsQuery"))),
            /** Only for measurements: {@link PipelineStatistics}. */
            PIPELINE_STATISTICS = new Group("pipeline statistics", Set.of(KHRPipelineExecutableProperties.VK_KHR_PIPELINE_EXECUTABLE_PROPERTIES_EXTENSION_NAME),
                    Set.of(new Feature(VkPhysicalDevicePipelineExecutablePropertiesFeaturesKHR.class, "pipelineExecutableInfo"))),
            /** Memory outside the card without a stop: {@link HostPage}. */
            HOST_MEMORY = new Group("memory of the computer", Set.of(EXTExternalMemoryHost.VK_EXT_EXTERNAL_MEMORY_HOST_EXTENSION_NAME), Set.of()),
            /** Structures for the ray tracing cores, and shaders that search them: {@link TracedReflections}. */
            RAYS = new Group("ray queries", Set.of(KHRAccelerationStructure.VK_KHR_ACCELERATION_STRUCTURE_EXTENSION_NAME, KHRRayQuery.VK_KHR_RAY_QUERY_EXTENSION_NAME,
                    KHRDeferredHostOperations.VK_KHR_DEFERRED_HOST_OPERATIONS_EXTENSION_NAME),
                    Set.of(new Feature(VkPhysicalDeviceVulkan12Features.class, "bufferDeviceAddress"),
                            new Feature(VkPhysicalDeviceAccelerationStructureFeaturesKHR.class, "accelerationStructure"),
                            new Feature(VkPhysicalDeviceRayQueryFeaturesKHR.class, "rayQuery")));

    private GraphicsStorageFeatures() {}

    private static Feature core(String name) { return new Feature(VkPhysicalDeviceFeatures.class, name); }
    private static Feature mesh(String name) { return new Feature(VkPhysicalDeviceMeshShaderFeaturesEXT.class, name); }

    public static boolean requested() { return REQUESTED; }
    public static boolean meshShaders() { return TerrainMeshes.ENABLED; }
    /** Whether terrain is drawn by mesh shaders with or without a shader pack, so that they read the vertices. */
    public static boolean anyMeshShaders() { return TerrainMeshes.ENABLED || PlainTerrain.CLUSTERS; }

    /** Without these the game must not take the device. */
    public static List<Group> required() { return required(REQUESTED); }

    static List<Group> required(boolean request) {
        if (!request) return List.of();
        var result = new ArrayList<Group>();
        result.add(PASSES);
        result.add(PROGRAMS);
        if (WATER) result.add(WATER_BLENDING);
        if (anyMeshShaders()) result.add(MESHES);
        if (FrameTimeline.ENABLED) result.add(STATISTICS);
        if (PipelineStatistics.ENABLED) result.add(PIPELINE_STATISTICS);
        if (FrameTimeline.ENABLED && TerrainMeshes.ENABLED) result.add(MESH_STATISTICS);
        return List.copyOf(result);
    }

    /** What is used where the card has it. */
    public static List<Group> optional() {
        var result = new ArrayList<Group>();
        if (Offload.ENABLED) result.add(HOST_MEMORY);
        if (TracedReflections.WANTED) result.add(RAYS);
        return List.copyOf(result);
    }

    public record State(boolean requested, boolean vertexPipelineStoresAndAtomics, boolean fragmentStoresAndAtomics) {}

    /** Called with exactly what the game switched on for the device it created. */
    static State verifyEnabled(Set<String> extensions, Set<Feature> features) { return verifyEnabled(extensions, features, REQUESTED); }

    static State verifyEnabled(Set<String> extensions, Set<Feature> features, boolean request) {
        Objects.requireNonNull(extensions, "enabled extensions");
        TracedReflections.possible(RAYS.in(extensions, features));
        boolean vertex = features.contains(VERTEX), fragment = features.contains(FRAGMENT);
        if (request && WATER && !features.contains(INDEPENDENT_BLEND)) throw new IllegalStateException("Native water requires independentBlend on the game device");
        if (request && !features.contains(DISCARD)) throw new IllegalStateException("The pack programs require shaderTerminateInvocation on the game device");
        if (request && (!vertex || !fragment)) throw new IllegalStateException("Requested graphics storage requires vertexPipelineStoresAndAtomics and fragmentStoresAndAtomics. Actual: vertex="
                + vertex + ", fragment=" + fragment);
        return new State(request, vertex, fragment);
    }
}
