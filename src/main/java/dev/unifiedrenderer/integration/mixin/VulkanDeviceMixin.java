package dev.unifiedrenderer.integration.mixin;

import dev.unifiedrenderer.game.DeviceSetup;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.api.BackendRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.unifiedrenderer.integration.GamePipelines;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.checkpoints.CheckpointExtension;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.unifiedrenderer.integration.RendererDiagnostics;
import org.lwjgl.vulkan.VkDevice;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Constructor descriptor verified against the Minecraft 26.3 release JAR. */
@Mixin(value = VulkanDevice.class, remap = false)
abstract class VulkanDeviceMixin {
    @Inject(method = "<init>", at = @At("TAIL"), require = 1)
    private void unifiedRenderer$captureDevice(VulkanInstance instance, VulkanPhysicalDevice physicalDevice,
                                              FeatureSet enabledFeatures, VkDevice vkDevice, long allocator,
                                              CheckpointExtension checkpoints, CallbackInfo callback) {
        RendererDiagnostics.captureGameDevice((VulkanDevice) (Object) this, physicalDevice, enabledFeatures.extensions(), DeviceSetup.features(enabledFeatures));
    }

    @WrapOperation(method = "compilePipeline", at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanRenderPipeline;compile(Lcom/mojang/renderpearl/backend/vulkan/VulkanDevice;Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline$CreateInfo;)Lcom/mojang/renderpearl/backend/vulkan/VulkanRenderPipeline;"))
    private VulkanRenderPipeline unifiedRenderer$compile(VulkanDevice device, com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo info, Operation<VulkanRenderPipeline> compile) {
        return GamePipelines.make(() -> compile.call(device, info));
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void unifiedRenderer$closes(CallbackInfo callback) { GamePipelines.deviceCloses(); }

    @Inject(method = "close", at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/vma/Vma;vmaDestroyAllocator(J)V"))
    private void unifiedRenderer$destroyRest(CallbackInfo callback) { GamePipelines.destroyRest(); }
}
