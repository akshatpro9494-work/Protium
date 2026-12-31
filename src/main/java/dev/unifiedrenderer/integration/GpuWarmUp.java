package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.commands.GpuQueryPool;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.unifiedrenderer.compiler.VulkanShaderCompiler;
import dev.unifiedrenderer.settings.Setting;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkComputePipelineCreateInfo;
import org.lwjgl.vulkan.VkDescriptorBufferInfo;
import org.lwjgl.vulkan.VkDescriptorSetLayoutBinding;
import org.lwjgl.vulkan.VkDescriptorSetLayoutCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPipelineLayoutCreateInfo;
import org.lwjgl.vulkan.VkPushConstantRange;
import org.lwjgl.vulkan.VkShaderModuleCreateInfo;
import org.lwjgl.vulkan.VkWriteDescriptorSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import static org.lwjgl.vulkan.KHRPushDescriptor.VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR;
import static org.lwjgl.vulkan.KHRPushDescriptor.vkCmdPushDescriptorSetKHR;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Gives the graphics card work while the game still draws and the shaders are about to start. The game's own picture is so light that
 * the driver runs the card at a third of its clock, and it takes about five seconds under load to raise it. Without this those are the first
 * seconds of the shaders, at a third of their frame rate. Render thread only; one object per start.
 */
final class GpuWarmUp {
    private static final Logger LOGGER = LoggerFactory.getLogger("Protium");
    /** What the work should take in each frame: enough to keep the card busy, and the game still runs smoothly. */
    private static final double MILLIS = 8, BRIDGE_MILLIS = 30,
            /** Behind a loading screen nobody sees how smooth the game runs. */
            COVERED_MILLIS = 30;
    /** Invocations of a dispatch, and the rounds of the first one. */
    private static final int GROUPS_X = 1024, GROUPS_Y = 32, FIRST_ROUNDS = 100, MOST_ROUNDS = 20_000;
    /** The clock is up once the same work got less than this part faster during {@link #SETTLED_NANOS}. */
    private static final double FASTER = .05;
    private static final long SETTLED_NANOS = 800_000_000L, SHORTEST_NANOS = 1_800_000_000L, LONGEST_NANOS = 8_000_000_000L,
            /** Should the shaders still not start by then, the game gets the card back. */
            GIVE_UP_NANOS = 60_000_000_000L;
    /** More than the frames the game keeps in flight. */
    private static final int SLOTS = 4;
    private static final String SOURCE = """
            #version 450
            layout(local_size_x=64) in;
            layout(std430,set=0,binding=0) buffer Result{float result;};
            layout(push_constant) uniform Work{int rounds;};
            void main(){
                vec4 value=vec4(gl_GlobalInvocationID.xyx,1)*0.001;
                for(int i=0;i<rounds;i++)value=fract(value*1.37+value.yzwx*0.61+0.1);
                if(value.x<-1.0)result=value.y;
            }
            """;

    /** Compiled in the background, as it takes longer than a frame. */
    private static final class Program {
        static final CompletableFuture<byte[]> CODE = CompletableFuture.supplyAsync(() -> {
            try (var compiler = new VulkanShaderCompiler()) {
                return compiler.compile("Protium", "warm-up.comp", VulkanShaderCompiler.Stage.COMPUTE, SOURCE, VulkanShaderCompiler.Optimization.SIZE).spirv();
            }
        });
    }

    private final VkDevice device = RendererDiagnostics.borrowedVulkanDevice().vkDevice();
    private final VulkanCommandEncoder encoder = RendererDiagnostics.borrowedVulkanDevice().createCommandEncoder();
    private final VulkanGpuBuffer result;
    private final GpuQueryPool[] times = new GpuQueryPool[SLOTS];
    private final int[] rounds = new int[SLOTS];
    private final double millisPerTick;
    private long set, layout, module, pipeline;
    private final long began = System.nanoTime();
    private int frame, next = FIRST_ROUNDS;
    /** Time of a round now, and the one the clock is judged by with the moment it was measured. */
    private double perRound, judged;
    private long judgedAt;
    private boolean warm, closed;
    /** The last work before the shaders: wanted, and done. */
    private boolean bridge, bridged;

    GpuWarmUp() {
        byte[] compute = Program.CODE.join();
        result = (VulkanGpuBuffer) RenderSystem.getDevice().createBuffer(() -> "Unified warm-up", GpuBuffer.USAGE_VERTEX, 16);
        for (int i = 0; i < SLOTS; i++) times[i] = RenderSystem.getDevice().createTimestampQueryPool(2);
        try (var stack = MemoryStack.stackPush()) {
            var properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(device.getPhysicalDevice(), properties);
            millisPerTick = properties.limits().timestampPeriod() / 1e6;
            var handle = stack.mallocLong(1);
            var binding = VkDescriptorSetLayoutBinding.calloc(1, stack);
            binding.get(0).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER);
            check(vkCreateDescriptorSetLayout(device, VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default()
                    .flags(VK_DESCRIPTOR_SET_LAYOUT_CREATE_PUSH_DESCRIPTOR_BIT_KHR).pBindings(binding), null, handle));
            set = handle.get(0);
            var push = VkPushConstantRange.calloc(1, stack);
            push.get(0).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT).size(Integer.BYTES);
            check(vkCreatePipelineLayout(device, VkPipelineLayoutCreateInfo.calloc(stack).sType$Default().pSetLayouts(stack.longs(set))
                    .pPushConstantRanges(push), null, handle));
            layout = handle.get(0);
            var code = MemoryUtil.memAlloc(compute.length).put(compute).flip();
            try { check(vkCreateShaderModule(device, VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code), null, handle)); }
            finally { MemoryUtil.memFree(code); }
            module = handle.get(0);
            var create = VkComputePipelineCreateInfo.calloc(1, stack);
            create.get(0).sType$Default().layout(layout).stage().sType$Default().module(module).stage(VK_SHADER_STAGE_COMPUTE_BIT).pName(stack.UTF8("main"));
            check(vkCreateComputePipelines(device, PipelineStore.handle(device), create, null, handle));
            pipeline = handle.get(0);
        } catch (RuntimeException | LinkageError failure) {
            close();
            throw failure;
        }
    }

    /** Prepares for a later start. */
    static void load() { if (Setting.WARM_UP.on()) Objects.requireNonNull(Program.CODE); }

    /**
     * Whether the shaders can start in this frame: the card runs at its full clock, as far as its speed tells, and has work for the time
     * that the processor needs for their first frame.
     */
    boolean ready() {
        bridge = warm;
        return bridged;
    }

    /**
     * Once in a frame that the game draws, until the shaders start: without work the card would slow down again.
     *
     * @param covered whether a loading screen hides the game
     */
    void step(boolean covered) {
        if (closed || System.nanoTime() - began > GIVE_UP_NANOS) return;
        int slot = frame++ % SLOTS;
        if (frame > SLOTS) measure(slot);
        long now = System.nanoTime();
        if (perRound > 0) {
            next = (int) Math.clamp((covered ? COVERED_MILLIS : MILLIS) / perRound, 1, MOST_ROUNDS);
            if (judgedAt == 0 || perRound < judged * (1 - FASTER)) {
                judged = perRound;
                judgedAt = now;
            }
        }
        if (!warm && (judgedAt != 0 && now - judgedAt > SETTLED_NANOS && now - began > SHORTEST_NANOS || now - began > LONGEST_NANOS)) {
            warm = true;
            LOGGER.info("The graphics card is up to speed after {} ms", (now - began) / 1_000_000);
        }
        if (bridge && perRound > 0) next = (int) Math.clamp(BRIDGE_MILLIS / perRound, 1, MOST_ROUNDS);
        bridged = bridge;
        rounds[slot] = next;
        encoder.writeTimestamp(times[slot], 0);
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            vkCmdBindPipeline(commands, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
            var write = VkWriteDescriptorSet.calloc(1, stack);
            write.get(0).sType$Default().descriptorCount(1).descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                    .pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer(result.vkBuffer()).range(result.size()));
            vkCmdPushDescriptorSetKHR(commands, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, write);
            vkCmdPushConstants(commands, layout, VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.ints(next));
            vkCmdDispatch(commands, GROUPS_X, GROUPS_Y, 1);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            check(vkEndCommandBuffer(commands));
        }
        encoder.execute(commands);
        encoder.writeTimestamp(times[slot], 1);
    }

    private void measure(int slot) {
        var values = times[slot].getValues(0, 2);
        if (values[0].isPresent() && values[1].isPresent()) perRound = (values[1].getAsLong() - values[0].getAsLong()) * millisPerTick / rounds[slot];
    }

    /** Its objects go once no submitted frame uses them. */
    void close() {
        if (closed) return;
        closed = true;
        result.close();
        for (var pool : times) pool.close();
        encoder.queueForDestroy(() -> {
            vkDestroyPipeline(device, pipeline, null);
            vkDestroyShaderModule(device, module, null);
            vkDestroyPipelineLayout(device, layout, null);
            vkDestroyDescriptorSetLayout(device, set, null);
        });
    }

    private static void check(int code) {
        if (code != VK_SUCCESS) throw new IllegalStateException("Could not prepare the graphics card for the shaders: " + code);
    }
}
