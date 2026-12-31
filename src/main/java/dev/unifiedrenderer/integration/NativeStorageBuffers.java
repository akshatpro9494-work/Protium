package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import java.util.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Owned device-local SSBOs on the current game Vulkan device and encoder. This owner records
 * into caller-supplied game command buffers; it never ends, executes or submits them.
 */
public final class NativeStorageBuffers {
    /** Vulkan buffer fill/copy and this bounded SSBO ABI require positive four-byte sizes. */
    public record Spec(long bytes) {
        public Spec {
            if(bytes<=0||(bytes&3L)!=0)throw new IllegalArgumentException("Storage buffer size must be a positive multiple of four bytes");
        }
    }
    private static final int USAGE=VK_BUFFER_USAGE_STORAGE_BUFFER_BIT|VK_BUFFER_USAGE_TRANSFER_SRC_BIT|VK_BUFFER_USAGE_TRANSFER_DST_BIT;
    private static final int MAX_OWNED_BUFFERS=4096;
    private final VulkanDevice backend;
    private final VulkanCommandEncoder encoder;
    private final VkDevice device;
    private final Thread thread;
    private final long budget,maxStorageBufferRange;
    private final List<Buffer> buffers=new ArrayList<>();
    private final Set<Buffer> pendingInitialized=Collections.newSetFromMap(new IdentityHashMap<>());
    private long chargedBytes;
    private VkCommandBuffer recording;
    private boolean retired,poisoned;

    public NativeStorageBuffers(VulkanDevice backend,VulkanCommandEncoder encoder,long lifetimeNativeByteBudget) {
        RenderSystem.assertOnRenderThread();
        if(lifetimeNativeByteBudget<=0)throw new IllegalArgumentException("Storage buffer budget must be positive");
        this.backend=Objects.requireNonNull(backend,"backend");this.encoder=Objects.requireNonNull(encoder,"encoder");
        device=backend.vkDevice();thread=Thread.currentThread();budget=lifetimeNativeByteBudget;checkOwner();
        try(MemoryStack stack=MemoryStack.stackPush()) {
            var properties=VkPhysicalDeviceProperties.calloc(stack);vkGetPhysicalDeviceProperties(device.getPhysicalDevice(),properties);
            maxStorageBufferRange=Integer.toUnsignedLong(properties.limits().maxStorageBufferRange());
            require(maxStorageBufferRange>0,"Actual device reports no storage buffer descriptor range");
            var count=stack.ints(0);vkGetPhysicalDeviceQueueFamilyProperties(device.getPhysicalDevice(),count,null);
            require(count.get(0)>0&&count.get(0)<=1024,"Unexpected physical queue-family count");
            int family=backend.graphicsQueue().queueFamilyIndex();
            try(var families=VkQueueFamilyProperties.calloc(count.get(0))) {
                vkGetPhysicalDeviceQueueFamilyProperties(device.getPhysicalDevice(),count,families);
                require(family>=0&&family<count.get(0)&&families.get(family).queueCount()>0
                        &&(families.get(family).queueFlags()&VK_QUEUE_COMPUTE_BIT)!=0,
                        "The existing game graphics command-pool family does not support compute");
            }
        }
    }
    /** Pure range validation. The device getter is uint32 even when its Java int is negative. */
    public static void validateStorageRange(Spec spec,long unsignedMaxStorageBufferRange) {
        Objects.requireNonNull(spec,"spec");
        if(unsignedMaxStorageBufferRange<=0||unsignedMaxStorageBufferRange>0xffff_ffffL)
            throw new IllegalArgumentException("Actual storage descriptor range must be an unsigned 32-bit positive value");
        if(spec.bytes()>unsignedMaxStorageBufferRange)
            throw new IllegalArgumentException("Storage buffer descriptor range exceeds the actual device limit: "+spec.bytes()+" > "+unsignedMaxStorageBufferRange);
    }
    /** Pure actual-allocation accounting. Charges remain for this owner's entire lifetime. */
    public static long checkedAllocationCharge(long charged,long allocation,long lifetimeBudget) {
        if(lifetimeBudget<=0||charged<0||charged>lifetimeBudget||allocation<=0)
            throw new IllegalArgumentException("Invalid native storage allocation accounting");
        if(allocation>lifetimeBudget-charged)throw new IllegalArgumentException("Native storage buffer allocation exceeds remaining lifetime budget");
        return Math.addExact(charged,allocation);
    }
    /** Pure bounds/overflow preflight for exact VkBufferCopy byte ranges; zero-length copies are unsupported. */
    public static void validateCopyRange(Spec source,long sourceOffset,long destinationOffset,long byteCount,long destinationCapacity) {
        Objects.requireNonNull(source,"source");
        if(sourceOffset<0||destinationOffset<0||byteCount<=0||destinationCapacity<0
                ||(sourceOffset&3L)!=0||(destinationOffset&3L)!=0||(byteCount&3L)!=0
                ||sourceOffset>source.bytes()||byteCount>source.bytes()-sourceOffset
                ||destinationOffset>destinationCapacity||byteCount>destinationCapacity-destinationOffset)
            throw new IllegalArgumentException("Storage buffer copy requires aligned, positive and fully contained source/destination ranges");
    }
    public Buffer create(Spec spec) {
        checkUsable();require(recording==null,"Append or abort the active storage buffer recording before allocation");
        validateStorageRange(spec,maxStorageBufferRange);
        checkedAllocationCharge(chargedBytes,spec.bytes(),budget);
        require(buffers.size()<MAX_OWNED_BUFFERS,"Storage buffer owner metadata count limit exceeded");
        Buffer buffer=new Buffer(spec);
        try(MemoryStack stack=MemoryStack.stackPush()) {
            var value=stack.mallocLong(1);
            var create=VkBufferCreateInfo.calloc(stack).sType$Default().size(spec.bytes()).usage(USAGE).sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            check(vkCreateBuffer(device,create,null,value),"create owned storage buffer");buffer.handle=value.get(0);
            var requirements=VkMemoryRequirements.calloc(stack);vkGetBufferMemoryRequirements(device,buffer.handle,requirements);
            long nextCharge=checkedAllocationCharge(chargedBytes,requirements.size(),budget);
            var properties=VkPhysicalDeviceMemoryProperties.calloc(stack);vkGetPhysicalDeviceMemoryProperties(device.getPhysicalDevice(),properties);
            int type=-1;
            for(int i=0;i<properties.memoryTypeCount();i++)
                if((requirements.memoryTypeBits()&(1<<i))!=0&&(properties.memoryTypes(i).propertyFlags()&VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)!=0){type=i;break;}
            require(type>=0,"No compatible device-local storage buffer memory type");
            var allocation=VkMemoryAllocateInfo.calloc(stack).sType$Default().allocationSize(requirements.size()).memoryTypeIndex(type);
            check(vkAllocateMemory(device,allocation,null,value),"allocate owned storage buffer memory");buffer.memory=value.get(0);
            buffer.allocationBytes=requirements.size();buffer.memoryTypeIndex=type;chargedBytes=nextCharge;
            check(vkBindBufferMemory(device,buffer.handle,buffer.memory,0),"bind owned storage buffer memory");
            buffers.add(buffer);return buffer;
        }catch(RuntimeException|LinkageError|AssertionError failure) {
            if(buffer.handle!=0||buffer.memory!=0) {
                if(!buffers.contains(buffer))buffers.add(buffer);
                try{buffer.queueRetirement();}catch(RuntimeException|LinkageError cleanupFailure){failure.addSuppressed(cleanupFailure);}
            }
            throw failure;
        }
    }
    /** Explicit whole-buffer zero definition. No initialization is inferred from allocation. */
    public void clearZero(VkCommandBuffer commands,Buffer buffer) { fill(commands,buffer,0); }
    /** Defines the whole buffer by repeating one word. */
    public void fill(VkCommandBuffer commands,Buffer buffer,int word) {
        validate(commands,buffer);beginRecording(commands);
        try(MemoryStack stack=MemoryStack.stackPush()) {
            barrier(commands,buffer,0,buffer.spec.bytes(),VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,stack);
            vkCmdFillBuffer(commands,buffer.handle,0,buffer.spec.bytes(),word);
            barrier(commands,buffer,0,buffer.spec.bytes(),VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
            pendingInitialized.add(buffer);
        }catch(RuntimeException|LinkageError|AssertionError failure){poisoned=true;throw failure;}
    }
    /** Read/write dependency before a later compute dispatch on an explicitly defined SSBO. */
    public void prepareCompute(VkCommandBuffer commands,Buffer buffer) {
        prepareAccess(commands, buffer, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    }
    public void prepareFragmentRead(VkCommandBuffer commands, Buffer buffer) {
        prepareAccess(commands, buffer, VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT, VK_ACCESS_SHADER_READ_BIT);
    }
    private void prepareAccess(VkCommandBuffer commands, Buffer buffer, int stage, int access) {
        validate(commands,buffer);require(isDefined(buffer),"Storage buffer has no committed or current-recording initialization");beginRecording(commands);
        try(MemoryStack stack=MemoryStack.stackPush()) {
            barrier(commands,buffer,0,buffer.spec.bytes(),VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT,
                    stage,access,stack);
        }catch(RuntimeException|LinkageError|AssertionError failure){poisoned=true;throw failure;}
    }
    /**
     * Copy a bounded source slice. Destination must be a distinct caller-owned TRANSFER_DST buffer
     * on this VkDevice with the supplied true capacity. Caller records its host barrier and fence.
     */
    public void copyToBuffer(VkCommandBuffer commands,Buffer source,long sourceOffset,long destination,
                             long destinationOffset,long byteCount,long destinationCapacity) {
        validate(commands,source);require(isDefined(source),"Storage buffer copy source is uninitialized");
        require(destination!=0&&destination!=source.handle,"Storage readback requires a distinct caller-owned destination buffer");
        validateCopyRange(source.spec,sourceOffset,destinationOffset,byteCount,destinationCapacity);beginRecording(commands);
        try(MemoryStack stack=MemoryStack.stackPush()) {
            barrier(commands,source,sourceOffset,byteCount,VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT,stack);
            var region=VkBufferCopy.calloc(1,stack);region.get(0).srcOffset(sourceOffset).dstOffset(destinationOffset).size(byteCount);
            vkCmdCopyBuffer(commands,source.handle,destination,region);
            barrier(commands,source,sourceOffset,byteCount,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
        }catch(RuntimeException|LinkageError|AssertionError failure){poisoned=true;throw failure;}
    }
    /** Define the complete SSBO from a caller-owned transfer source. */
    public void upload(VkCommandBuffer commands, Buffer target, long source, long sourceBytes) {
        validate(commands, target);
        require(source != 0 && source != target.handle && sourceBytes == target.spec.bytes(), "Upload requires the complete storage buffer");
        beginRecording(commands);
        try (var stack = MemoryStack.stackPush()) {
            barrier(commands, target, 0, sourceBytes, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT, stack);
            var region = VkBufferCopy.calloc(1, stack);
            region.get(0).size(sourceBytes);
            vkCmdCopyBuffer(commands, source, target.handle, region);
            barrier(commands, target, 0, sourceBytes, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_ACCESS_TRANSFER_WRITE_BIT,
                    VK_PIPELINE_STAGE_ALL_GRAPHICS_BIT, VK_ACCESS_SHADER_READ_BIT, stack);
            pendingInitialized.add(target);
        } catch (RuntimeException | LinkageError | AssertionError error) {
            poisoned = true;
            throw error;
        }
    }
    /**
     * Call exactly after the same command buffer was successfully appended by the image owner or
     * shared game encoder. This is a caller-confirmed append contract, not a GPU-completion signal.
     * It deliberately records no end/execute/submit operation, allowing images and SSBOs in one buffer.
     */
    public void completeAppend(VkCommandBuffer commands) {
        checkUsable();Objects.requireNonNull(commands,"commands");
        if(recording==null||recording!=commands) {
            poisoned=true;throw new IllegalStateException("No matching storage buffer recording was confirmed as appended");
        }
        for(Buffer buffer:pendingInitialized)buffer.initialized=true;
        pendingInitialized.clear();recording=null;
    }
    /** Abandon uncertain recorded initialization. Only retirement and detached diagnostics remain valid. */
    public void abortRecording() {checkOwner();poisoned=true;pendingInitialized.clear();recording=null;}
    public long chargedAllocationBytes(){checkOwner();return chargedBytes;}
    public long maxStorageBufferRangeBytes(){return maxStorageBufferRange;}
    /** Idempotent, game-deferred retirement; no native destroy or blocking wait runs here. */
    public void retire() {
        checkThread();if(retired)return;checkOwner();
        poisoned=true;pendingInitialized.clear();recording=null;
        for(Buffer buffer:buffers)buffer.queueRetirement();
        retired=true;
    }
    /** CPU retirement evidence only; failures remain available through cleanupErrors. */
    public boolean destructionCompleted(){return retired&&buffers.stream().allMatch(buffer->buffer.destroyed);}
    public List<String> cleanupErrors(){return buffers.stream().flatMap(buffer->buffer.errors.stream()).toList();}
    private boolean isDefined(Buffer buffer){return buffer.initialized||pendingInitialized.contains(buffer);}
    private void validate(VkCommandBuffer commands,Buffer buffer) {
        checkUsable();Objects.requireNonNull(commands,"commands");validateBuffer(buffer);
        require(commands.getDevice()==device,"Storage buffer command buffer belongs to another VkDevice");
        require(recording==null||recording==commands,"Confirm append or abort the current storage buffer recording before another command buffer");
    }
    private void validateBuffer(Buffer buffer) {
        require(buffer!=null&&buffer.owner()==this&&!buffer.queued&&!buffer.destructionAttempted&&!buffer.destroyed
                &&buffer.handle!=0&&buffer.memory!=0,"Foreign, incomplete or retired storage buffer");
    }
    private void beginRecording(VkCommandBuffer commands){recording=commands;}
    private void checkThread(){RenderSystem.assertOnRenderThread();require(Thread.currentThread()==thread,"Storage buffers are render-thread confined");}
    private void checkOwner() {
        checkThread();require(!retired,"Storage buffer owner is retired");
        require(RendererDiagnostics.borrowedVulkanDevice()==backend&&backend.createCommandEncoder()==encoder,
                "The current game storage buffer device or shared encoder changed");
    }
    private void checkUsable(){checkOwner();require(!poisoned,"Storage buffer recording is poisoned; retire and recreate this owner");}
    private static void barrier(VkCommandBuffer commands,Buffer buffer,long offset,long bytes,int sourceStage,int sourceAccess,
                                int destinationStage,int destinationAccess,MemoryStack stack) {
        var memory=VkBufferMemoryBarrier.calloc(1,stack);
        memory.get(0).sType$Default().srcAccessMask(sourceAccess).dstAccessMask(destinationAccess)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .buffer(buffer.handle).offset(offset).size(bytes);
        vkCmdPipelineBarrier(commands,sourceStage,destinationStage,0,null,memory,null);
    }
    /** Accessors revalidate the owning buffer each time; this is not a durable raw-handle permission. */
    public final class DescriptorRange {
        private final Buffer buffer;
        private DescriptorRange(Buffer buffer){this.buffer=buffer;}
        public long buffer(){return buffer.handle();}
        public long offset(){buffer.checkLive();return 0;}
        public long range(){buffer.checkLive();return buffer.spec.bytes();}
    }
    /** Native handles are owned here. destroy is reserved for the game's deferred retirement callback. */
    public final class Buffer implements Destroyable {
        private final Spec spec;
        private final DescriptorRange descriptor;
        private long handle,memory,allocationBytes;
        private int memoryTypeIndex;
        private boolean initialized,queued,destructionAttempted,destroyed;
        private final List<String> errors=new ArrayList<>();
        private Buffer(Spec spec){this.spec=spec;descriptor=new DescriptorRange(this);}
        private NativeStorageBuffers owner(){return NativeStorageBuffers.this;}
        private void checkLive(){checkUsable();validateBuffer(this);}
        public long handle(){checkLive();return handle;}
        public DescriptorRange descriptor(){checkLive();return descriptor;}
        public Spec spec(){return spec;}
        public long allocationBytes(){return allocationBytes;}
        public int memoryTypeIndex(){return memoryTypeIndex;}
        /** Diagnostic of committed initialization, not proof of GPU completion or a lifetime extension. */
        public boolean initialized(){return initialized;}
        private void queueRetirement(){if(!queued){encoder.queueForDestroy(this);queued=true;}}
        @Override public void destroy() {
            require(queued,"Only the game deferred retirement path may destroy an owned storage buffer");
            if(destructionAttempted)return;destructionAttempted=true;
            if(handle!=0)cleanup("buffer",()->vkDestroyBuffer(device,handle,null));handle=0;
            if(memory!=0)cleanup("memory",()->vkFreeMemory(device,memory,null));memory=0;
            destroyed=errors.isEmpty();
        }
        private void cleanup(String label,Runnable action){try{action.run();}catch(RuntimeException|LinkageError failure){errors.add(label+": "+failure);}}
    }
    private static void check(int result,String action){if(result!=VK_SUCCESS)throw new IllegalStateException(action+": VkResult="+result);}
    private static void require(boolean condition,String message){if(!condition)throw new IllegalStateException(message);}
}
