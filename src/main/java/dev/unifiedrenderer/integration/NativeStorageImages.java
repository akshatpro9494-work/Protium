package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.integration.NativeGraphicsBindings.Scalar;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import java.util.*;
import static org.lwjgl.vulkan.VK10.*;

/** Owned, single-mip 2D/3D storage images on the existing game device; no submit or borrowed-image mutation. */
public final class NativeStorageImages {
    public enum Format {
        R8_UINT(VK_FORMAT_R8_UINT,1,"r8ui",Scalar.UINT), R16_UINT(VK_FORMAT_R16_UINT,2,"r16ui",Scalar.UINT),
        R32_SINT(VK_FORMAT_R32_SINT,4,"r32i",Scalar.SINT), R32_UINT(VK_FORMAT_R32_UINT,4,"r32ui",Scalar.UINT),
        RGBA16_SFLOAT(VK_FORMAT_R16G16B16A16_SFLOAT,8,"rgba16f",Scalar.FLOAT), RGBA8_UNORM(VK_FORMAT_R8G8B8A8_UNORM,4,"rgba8",Scalar.FLOAT);
        private final int vk,bytes;
        /** The layout qualifier in GLSL. */
        final String glsl;
        final Scalar scalar;
        Format(int vk,int bytes,String glsl,Scalar scalar){this.vk=vk;this.bytes=bytes;this.glsl=glsl;this.scalar=scalar;}
        public int vkFormat(){return vk;}
        public int bytesPerTexel(){return bytes;}
    }
    public record Spec(Format format,int width,int height,int depth,boolean threeDimensional) {
        public Spec {
            Objects.requireNonNull(format);
            if(width<1||height<1||depth<1||(!threeDimensional&&depth!=1))throw new IllegalArgumentException("Invalid 2D/3D storage extent");
            logicalBytes(format,width,height,depth);
        }
        public long logicalBytes(){return logicalBytes(format,width,height,depth);}
        private static long logicalBytes(Format format,int width,int height,int depth){
            return Math.multiplyExact(Math.multiplyExact(Math.multiplyExact((long)width,height),depth),format.bytesPerTexel());
        }
    }
    private static final int USAGE=VK_IMAGE_USAGE_STORAGE_BIT|VK_IMAGE_USAGE_SAMPLED_BIT|VK_IMAGE_USAGE_TRANSFER_SRC_BIT|VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    private final VulkanDevice backend;
    private final VulkanCommandEncoder encoder;
    private final VkDevice device;
    private final Thread thread;
    private final long budget;
    private long chargedBytes;
    private final List<Image> images=new ArrayList<>();
    private boolean retired,poisoned;
    private VkCommandBuffer recording;
    public NativeStorageImages(VulkanDevice backend,VulkanCommandEncoder encoder,long lifetimeNativeByteBudget){
        RenderSystem.assertOnRenderThread();
        this.backend=Objects.requireNonNull(backend);this.encoder=Objects.requireNonNull(encoder);device=backend.vkDevice();thread=Thread.currentThread();
        if(lifetimeNativeByteBudget<=0)throw new IllegalArgumentException("Storage image budget must be positive");budget=lifetimeNativeByteBudget;
        checkOwner();
    }
    public Image create(Spec spec){
        checkOwner();require(recording==null&&!poisoned,"Storage image recording is pending or poisoned");Objects.requireNonNull(spec);
        if(spec.logicalBytes()>budget-chargedBytes)throw new IllegalArgumentException("Storage image exceeds remaining byte budget");
        require(images.size()<64,"Storage image owner exceeds its 64-image lifetime bound");
        Image image=new Image(spec);images.add(image);
        try(MemoryStack stack=MemoryStack.stackPush()) {
            var format=VkFormatProperties.calloc(stack);vkGetPhysicalDeviceFormatProperties(device.getPhysicalDevice(),spec.format().vkFormat(),format);
            int wanted=VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT|VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT|org.lwjgl.vulkan.VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT|org.lwjgl.vulkan.VK11.VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
            require((format.optimalTilingFeatures()&wanted)==wanted,"Storage image format lacks exact optimal-tiling usage support: "+spec.format());
            image.formatFeatureFlags=format.optimalTilingFeatures();
            var limits=VkImageFormatProperties.calloc(stack);
            check(vkGetPhysicalDeviceImageFormatProperties(device.getPhysicalDevice(),spec.format().vkFormat(),spec.threeDimensional()?VK_IMAGE_TYPE_3D:VK_IMAGE_TYPE_2D,VK_IMAGE_TILING_OPTIMAL,USAGE,0,limits),"query exact storage image support");
            require(spec.width()<=limits.maxExtent().width()&&spec.height()<=limits.maxExtent().height()&&spec.depth()<=limits.maxExtent().depth()
                    &&(limits.sampleCounts()&VK_SAMPLE_COUNT_1_BIT)!=0&&limits.maxMipLevels()>=1&&spec.logicalBytes()<=limits.maxResourceSize(),"Storage image exceeds actual format/type/usage limits");
            var create=VkImageCreateInfo.calloc(stack).sType$Default().imageType(spec.threeDimensional()?VK_IMAGE_TYPE_3D:VK_IMAGE_TYPE_2D)
                    .format(spec.format().vkFormat()).mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(USAGE).sharingMode(VK_SHARING_MODE_EXCLUSIVE).initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
            create.extent().set(spec.width(),spec.height(),spec.depth());var value=stack.mallocLong(1);
            check(vkCreateImage(device,create,null,value),"create owned storage image");image.image=value.get(0);
            var requirements=VkMemoryRequirements.calloc(stack);vkGetImageMemoryRequirements(device,image.image,requirements);
            require(requirements.size()<=budget-chargedBytes,"Native storage allocation exceeds remaining byte budget");
            var memory=VkPhysicalDeviceMemoryProperties.calloc(stack);vkGetPhysicalDeviceMemoryProperties(device.getPhysicalDevice(),memory);
            int type=-1;
            for(int i=0;i<memory.memoryTypeCount();i++)if((requirements.memoryTypeBits()&(1<<i))!=0&&(memory.memoryTypes(i).propertyFlags()&VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)!=0){type=i;break;}
            require(type>=0,"No compatible device-local storage image memory");
            var allocate=VkMemoryAllocateInfo.calloc(stack).sType$Default().allocationSize(requirements.size()).memoryTypeIndex(type);
            check(vkAllocateMemory(device,allocate,null,value),"allocate owned storage image memory");image.memory=value.get(0);
            image.allocationBytes=requirements.size();chargedBytes=Math.addExact(chargedBytes,image.allocationBytes);
            check(vkBindImageMemory(device,image.image,image.memory,0),"bind owned storage image memory");
            var view=VkImageViewCreateInfo.calloc(stack).sType$Default().image(image.image).viewType(spec.threeDimensional()?VK_IMAGE_VIEW_TYPE_3D:VK_IMAGE_VIEW_TYPE_2D).format(spec.format().vkFormat());
            view.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).baseMipLevel(0).levelCount(1).baseArrayLayer(0).layerCount(1);
            check(vkCreateImageView(device,view,null,value),"create owned storage image view");image.view=value.get(0);
            return image;
        }catch(RuntimeException|LinkageError|AssertionError failure){image.retire();throw failure;}
    }
    /** All image initialization is explicit. Calling this discards the previous contents. */
    public void clearZero(VkCommandBuffer commands,Image image){
        validate(commands,image);
        try(MemoryStack stack=MemoryStack.stackPush()){
            transition(commands,image,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,stack);
            var color=VkClearColorValue.calloc(stack);var range=VkImageSubresourceRange.calloc(1,stack);
            range.get(0).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
            vkCmdClearColorImage(commands,image.image,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,color,range);image.initialized=true;
            transition(commands,image,VK_IMAGE_LAYOUT_GENERAL,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
        }
    }
    /** Explicit dependency before compute accesses, including repeated dispatches/atomics on the same queue. */
    public void prepareCompute(VkCommandBuffer commands,Image image){
        validate(commands,image);require(image.initialized,"Storage image has not been explicitly initialized");
        try(MemoryStack stack=MemoryStack.stackPush()){transition(commands,image,VK_IMAGE_LAYOUT_GENERAL,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);}
    }
    /** Establish graphics storage visibility in GENERAL before entering dynamic rendering. */
    public void prepareGraphics(VkCommandBuffer commands, Image image, int stages) {
        int supported = VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
        require(stages != 0 && (stages & ~supported) == 0, "Expected an explicit vertex or fragment storage consumer");
        validate(commands, image);
        require(image.initialized, "Storage image has not been explicitly initialized");
        try (MemoryStack stack = MemoryStack.stackPush()) {
            transition(commands, image, VK_IMAGE_LAYOUT_GENERAL, stages, VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT, stack);
        }
    }
    public record Box(int x,int y,int z,int width,int height,int depth){
        public Box{if(x<0||y<0||z<0||width<1||height<1||depth<1)throw new IllegalArgumentException("Invalid owned image copy box");}
        public long bytes(Format format){return Math.multiplyExact(Math.multiplyExact(Math.multiplyExact((long)width,height),depth),Objects.requireNonNull(format).bytesPerTexel());}
        public boolean fits(Spec spec){return (long)x+width<=spec.width()&&(long)y+height<=spec.height()&&(long)z+depth<=spec.depth();}
    }
    /** Destination must be caller-owned COPY_DST buffer on this device. Caller supplies its true capacity and a later host barrier/fence. */
    public void copyToBuffer(VkCommandBuffer commands,Image source,long destination,long offset,long capacity){
        Objects.requireNonNull(source,"source");
        copyRegionToBuffer(commands,source,new Box(0,0,0,source.spec.width(),source.spec.height(),source.spec.depth()),destination,offset,capacity);
    }
    public void copyRegionToBuffer(VkCommandBuffer commands,Image source,Box box,long destination,long offset,long capacity){
        validate(commands,source);Objects.requireNonNull(box,"box");require(source.initialized,"Storage image readback source is uninitialized");
        require(box.fits(source.spec),"Storage readback box exceeds the owned image");
        require(destination!=0&&offset>=0&&(offset&3)==0&&offset%source.spec.format().bytesPerTexel()==0&&capacity>=offset&&box.bytes(source.spec.format())<=capacity-offset,"Invalid storage image readback range");
        try(MemoryStack stack=MemoryStack.stackPush()){
            transition(commands,source,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_READ_BIT,stack);
            var copy=VkBufferImageCopy.calloc(1,stack);copy.get(0).bufferOffset(offset);copy.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.get(0).imageOffset().set(box.x(),box.y(),box.z());copy.get(0).imageExtent().set(box.width(),box.height(),box.depth());
            vkCmdCopyImageToBuffer(commands,source.image,VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,destination,copy);
            transition(commands,source,VK_IMAGE_LAYOUT_GENERAL,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
        }
    }
    /** Full tightly packed upload from a caller-owned TRANSFER_SRC buffer on this device. Caller establishes source visibility. */
    public void copyFromBuffer(VkCommandBuffer commands,Image destination,long source,long offset,long capacity){
        Objects.requireNonNull(destination,"destination");
        copyRegionFromBuffer(commands, destination, new Box(0, 0, 0, destination.spec.width(), destination.spec.height(), destination.spec.depth()),
                source, offset, capacity);
    }
    /** Partial uploads preserve existing texels outside the box. Caller establishes source visibility. */
    public void copyRegionFromBuffer(VkCommandBuffer commands, Image destination, Box box, long source, long offset, long capacity) {
        Objects.requireNonNull(destination, "destination");
        Objects.requireNonNull(box, "box");
        if(source==0)throw new IllegalArgumentException("Upload source buffer is null");
        require(box.fits(destination.spec), "Storage upload box exceeds the owned image");
        long bytes = box.bytes(destination.spec.format());
        validateTransferRange(destination.spec.format(),bytes,offset,capacity);
        validate(commands,destination);
        require(destination.initialized || bytes == destination.spec.logicalBytes(), "Partial upload requires an initialized image");
        try(MemoryStack stack=MemoryStack.stackPush()){
            transition(commands,destination,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,VK_PIPELINE_STAGE_TRANSFER_BIT,VK_ACCESS_TRANSFER_WRITE_BIT,stack);
            var copy=VkBufferImageCopy.calloc(1,stack);copy.get(0).bufferOffset(offset);
            copy.get(0).imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.get(0).imageOffset().set(box.x(),box.y(),box.z());
            copy.get(0).imageExtent().set(box.width(),box.height(),box.depth());
            vkCmdCopyBufferToImage(commands,source,destination.image,VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,copy);
            destination.initialized=true;
            transition(commands,destination,VK_IMAGE_LAYOUT_GENERAL,VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,VK_ACCESS_SHADER_READ_BIT|VK_ACCESS_SHADER_WRITE_BIT,stack);
        }
    }
    /** Shared pure full-image upload bounds; capacity is the real buffer capacity, not allocation padding. */
    public static void validateTransferRange(Format format,long bytes,long offset,long capacity){
        Objects.requireNonNull(format,"format");
        if(bytes<=0||bytes%format.bytesPerTexel()!=0||offset<0||(offset&3)!=0||offset%format.bytesPerTexel()!=0
                ||capacity<offset||bytes>capacity-offset)throw new IllegalArgumentException("Invalid tightly packed image transfer range");
    }
    private void transition(VkCommandBuffer commands,Image image,int layout,int stage,int access,MemoryStack stack){
        var barrier=VkImageMemoryBarrier.calloc(1,stack);barrier.get(0).sType$Default().oldLayout(image.layout).newLayout(layout)
                .srcAccessMask(image.layout==VK_IMAGE_LAYOUT_UNDEFINED?0:VK_ACCESS_MEMORY_READ_BIT|VK_ACCESS_MEMORY_WRITE_BIT).dstAccessMask(access)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(image.image);
        barrier.get(0).subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
        vkCmdPipelineBarrier(commands,image.layout==VK_IMAGE_LAYOUT_UNDEFINED?VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT:VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,stage,0,null,null,barrier);image.layout=layout;
    }
    private void validate(VkCommandBuffer commands,Image image){checkOwner();require(!poisoned,"Storage image recording is poisoned");Objects.requireNonNull(commands);require(recording==null||recording==commands,"Append or abort the current storage recording before recording another buffer");require(commands.getDevice()==device,"Storage command buffer belongs to another device");require(image!=null&&image.owner()==this&&!image.queued&&!image.destroyed,"Foreign or retired storage image");recording=commands;}
    /** End and append exactly the buffer whose owned-image layouts were recorded. No independent submit. Failure poisons this owner. */
    public void append(VkCommandBuffer commands){
        checkOwner();Objects.requireNonNull(commands,"commands");require(!poisoned&&recording!=null&&recording==commands,"No matching storage image recording to append");
        try{check(vkEndCommandBuffer(commands),"end owned-image transient recording");encoder.execute(commands);recording=null;}
        catch(RuntimeException|LinkageError|AssertionError failure){poisoned=true;throw failure;}
    }
    /** Required when caller abandons a partially recorded buffer; this owner can only be retired afterwards. */
    public void abortRecording(){checkOwner();poisoned=true;}
    private void checkOwner(){RenderSystem.assertOnRenderThread();require(Thread.currentThread()==thread&&!retired,"Storage images are retired or called on another thread");require(RendererDiagnostics.borrowedVulkanDevice()==backend&&backend.createCommandEncoder()==encoder,"Game storage device/encoder changed");}
    public long chargedAllocationBytes(){checkOwner();return chargedBytes;}
    public void retire(){checkOwner();for(Image image:images)image.retire();retired=true;}
    public boolean destructionCompleted(){return retired&&images.stream().allMatch(image->image.destroyed);}
    public List<String> cleanupErrors(){return images.stream().flatMap(image->image.errors.stream()).toList();}
    public final class Image implements Destroyable {
        private final Spec spec;private long image,memory,view,allocationBytes;private int layout=VK_IMAGE_LAYOUT_UNDEFINED,formatFeatureFlags;
        private boolean initialized,queued,destructionAttempted,destroyed;private final List<String> errors=new ArrayList<>();
        private Image(Spec spec){this.spec=spec;}
        private NativeStorageImages owner(){return NativeStorageImages.this;}
        public Spec spec(){return spec;}
        long imageHandle(){checkOwner();require(!queued&&!destroyed,"Storage image is retired");return image;}
        public long view(){checkOwner();require(!queued&&!destroyed,"Storage image is retired");return view;}
        public long allocationBytes(){return allocationBytes;}
        public int formatFeatureFlags(){return formatFeatureFlags;}
        private void retire(){if(!queued){encoder.queueForDestroy(this);queued=true;}}
        @Override public void destroy(){
            require(queued,"Only game retirement may destroy an owned storage image");
            if(destructionAttempted)return;destructionAttempted=true;
            if(view!=0)cleanup("view",()->vkDestroyImageView(device,view,null));view=0;
            if(image!=0)cleanup("image",()->vkDestroyImage(device,image,null));image=0;
            if(memory!=0)cleanup("memory",()->vkFreeMemory(device,memory,null));memory=0;destroyed=errors.isEmpty();
        }
        private void cleanup(String name,Runnable action){try{action.run();}catch(RuntimeException|LinkageError failure){errors.add(name+": "+failure);}}
    }
    private static void check(int result,String action){if(result!=VK_SUCCESS)throw new IllegalStateException(action+": VkResult="+result);}
    private static void require(boolean condition,String message){if(!condition)throw new IllegalStateException(message);}
}
