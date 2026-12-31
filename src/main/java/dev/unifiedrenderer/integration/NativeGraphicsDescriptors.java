package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.unifiedrenderer.compiler.LegacyShaderTranslator;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import java.util.*;
import static org.lwjgl.vulkan.VK10.*;

/**
 * One immutable native graphics descriptor set on the current game device. Resources are borrowed,
 * not owned or transitioned here. The caller keeps them alive through GPU use, retires dependent
 * pipelines before this layout, then retires the resources. No update, submit or wait is performed.
 */
public final class NativeGraphicsDescriptors implements Destroyable, DescriptorBinding {
    public sealed interface Resource permits BufferResource,ImageResource {
        VkDevice device();
        Object lifetimeAnchor();
    }
    /** capacity is the actual VkBuffer size, not padded VkDeviceMemory allocation size. */
    public record BufferResource(VkDevice device,long buffer,long capacity,long offset,long range,
                                 long requiredAlignment,Object lifetimeAnchor) implements Resource {
        public BufferResource {
            Objects.requireNonNull(device,"resource device");Objects.requireNonNull(lifetimeAnchor,"buffer lifetime anchor");
            if(buffer==VK_NULL_HANDLE||capacity<=0||offset<0||range<=0||requiredAlignment<=0)
                throw new IllegalArgumentException("Invalid explicit native buffer descriptor");
        }
    }
    /** metadata must describe this actual view/sampler. Native owned-image anchors are cross-checked. */
    public record ImageResource(VkDevice device,long view,long sampler,int layout,
                                NativeGraphicsBindings.ImageMetadata metadata,Object lifetimeAnchor) implements Resource {
        public ImageResource {
            Objects.requireNonNull(device,"resource device");Objects.requireNonNull(metadata,"actual image metadata");
            Objects.requireNonNull(lifetimeAnchor,"image lifetime anchor");
            if(view==VK_NULL_HANDLE)throw new IllegalArgumentException("Image descriptor requires an actual live view");
        }
    }
    public static final class CreationFailure extends IllegalStateException {
        private static final long serialVersionUID=1L;
        private final transient NativeGraphicsDescriptors owner;
        private CreationFailure(Throwable failure,NativeGraphicsDescriptors owner){
            super("Native graphics descriptor creation failed; partial owner retained for game retirement",failure);this.owner=owner;
        }
        public NativeGraphicsDescriptors owner(){return owner;}
    }
    private static final int MAX_DESCRIPTORS=256;
    private final Thread thread=Thread.currentThread();
    private final VulkanDevice backend;
    private final VulkanCommandEncoder encoder;
    private final VkDevice device;
    private final NativeGraphicsBindings.Plan plan;
    private final Map<String,Resource> resources;
    private final boolean dynamicUniforms;
    private final List<String> errors=Collections.synchronizedList(new ArrayList<>());
    private long descriptorLayout,descriptorPool,descriptorSet;
    private volatile boolean queued,destructionAttempted,destroyed;

    private NativeGraphicsDescriptors(VulkanDevice backend,VulkanCommandEncoder encoder,
                                      NativeGraphicsBindings.Plan plan,Map<String,? extends Resource> resources,boolean dynamicUniforms){
        this.dynamicUniforms=dynamicUniforms;this.backend=Objects.requireNonNull(backend,"game backend");this.encoder=Objects.requireNonNull(encoder,"game encoder");
        device=backend.vkDevice();this.plan=Objects.requireNonNull(plan,"validated graphics bindings");
        Objects.requireNonNull(resources,"explicit resources");var copy=new TreeMap<String,Resource>();
        resources.forEach((name,resource)->copy.put(Objects.requireNonNull(name),Objects.requireNonNull(resource)));
        this.resources=Collections.unmodifiableMap(copy);
        checkActive();
    }
    /** Complete preflight occurs before any descriptor object is created. Partial native owners never escape unretained. */
    public static NativeGraphicsDescriptors create(VulkanDevice backend,VulkanCommandEncoder encoder,
                                                    NativeGraphicsBindings.Plan plan,Map<String,? extends Resource> resources){
        return create(backend,encoder,plan,resources,false);
    }
    /** As {@link #create}, but every uniform block takes its offset when the set is bound. */
    static NativeGraphicsDescriptors createWithDynamicUniforms(VulkanDevice backend,VulkanCommandEncoder encoder,
                                                    NativeGraphicsBindings.Plan plan,Map<String,? extends Resource> resources){
        return create(backend,encoder,plan,resources,true);
    }
    private static NativeGraphicsDescriptors create(VulkanDevice backend,VulkanCommandEncoder encoder,
                                                    NativeGraphicsBindings.Plan plan,Map<String,? extends Resource> resources,boolean dynamicUniforms){
        var owner=new NativeGraphicsDescriptors(backend,encoder,plan,resources,dynamicUniforms);
        owner.preflight();
        try{owner.allocateAndWrite();return owner;}
        catch(RuntimeException|Error failure){
            try{owner.retire();}catch(RuntimeException|Error queueFailure){failure.addSuppressed(queueFailure);}
            throw new CreationFailure(failure,owner);
        }
    }
    private void preflight(){
        checkActive();
        if(plan.descriptors().size()>MAX_DESCRIPTORS)throw new IllegalArgumentException("Native graphics descriptor owner exceeds 256 descriptors");
        var expected=new TreeSet<String>();
        for(var descriptor:plan.descriptors())if(!expected.add(descriptor.name()))throw new IllegalArgumentException("Duplicate descriptor identity");
        if(!expected.equals(resources.keySet()))throw new IllegalArgumentException("Explicit resources must match all and only the active descriptor names: "+expected);
        try(MemoryStack stack=MemoryStack.stackPush()){
            var properties=VkPhysicalDeviceProperties.calloc(stack);vkGetPhysicalDeviceProperties(device.getPhysicalDevice(),properties);
            var limits=properties.limits();
            require(Integer.toUnsignedLong(limits.maxBoundDescriptorSets())>=1,"Actual device cannot bind descriptor set0");
            validateCounts(limits);
            for(var descriptor:plan.descriptors()){
                Resource resource=resources.get(descriptor.name());
                require(resource.device()==device,"Explicit resource belongs to another VkDevice: "+descriptor.name());
                if(descriptor.kind()==NativeGraphicsBindings.Kind.UNIFORM_BUFFER||descriptor.kind()==NativeGraphicsBindings.Kind.STORAGE_BUFFER){
                    if(!(resource instanceof BufferResource buffer))throw new IllegalArgumentException("Expected buffer resource: "+descriptor.name());
                    NativeGraphicsBindings.validateBuffer(descriptor,new NativeGraphicsBindings.BufferView(buffer.capacity(),buffer.offset(),buffer.range(),buffer.requiredAlignment()),plan.limits());
                    boolean uniform=descriptor.kind()==NativeGraphicsBindings.Kind.UNIFORM_BUFFER;
                    long alignment=uniform?limits.minUniformBufferOffsetAlignment():limits.minStorageBufferOffsetAlignment();
                    long maxRange=Integer.toUnsignedLong(uniform?limits.maxUniformBufferRange():limits.maxStorageBufferRange());
                    require(alignment>0&&buffer.offset()%alignment==0&&buffer.range()<=maxRange,"Descriptor violates actual device buffer alignment/range: "+descriptor.name());
                    validateBufferAnchor(buffer);
                }else{
                    if(!(resource instanceof ImageResource image))throw new IllegalArgumentException("Expected image resource: "+descriptor.name());
                    NativeGraphicsBindings.validateImage(descriptor,image.metadata());
                    if(descriptor.kind()==NativeGraphicsBindings.Kind.STORAGE_IMAGE){
                        require(image.layout()==VK_IMAGE_LAYOUT_GENERAL&&image.sampler()==VK_NULL_HANDLE,"Storage descriptor requires explicit GENERAL layout and no sampler");
                    }else if(descriptor.kind()==NativeGraphicsBindings.Kind.COMBINED_IMAGE_SAMPLER){
                        require(image.sampler()!=VK_NULL_HANDLE&&(image.layout()==VK_IMAGE_LAYOUT_GENERAL||image.layout()==VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL),"Combined descriptor requires sampler and explicit GENERAL/SHADER_READ_ONLY layout");
                    }else throw new IllegalArgumentException("Unsupported descriptor kind");
                    validateImageAnchor(image);
                }
            }
        }
        boolean vertexWrites=plan.descriptors().stream().anyMatch(d->d.writableStages().contains(LegacyShaderTranslator.Stage.VERTEX));
        boolean fragmentWrites=plan.descriptors().stream().anyMatch(d->d.writableStages().contains(LegacyShaderTranslator.Stage.FRAGMENT));
        if(vertexWrites||fragmentWrites){
            var enabled=RendererDiagnostics.graphicsStorageFeatures();
            require(!vertexWrites||enabled.vertexPipelineStoresAndAtomics(),"Actual logical device lacks required vertex pipeline stores/atomics");
            require(!fragmentWrites||enabled.fragmentStoresAndAtomics(),"Actual logical device lacks required fragment stores/atomics");
        }
    }
    private void validateCounts(VkPhysicalDeviceLimits actual){
        var all=counts(null);
        require(all[0]<=Integer.toUnsignedLong(actual.maxDescriptorSetUniformBuffers())
                &&all[1]<=Integer.toUnsignedLong(actual.maxDescriptorSetSamplers())
                &&all[1]<=Integer.toUnsignedLong(actual.maxDescriptorSetSampledImages())
                &&all[2]<=Integer.toUnsignedLong(actual.maxDescriptorSetStorageBuffers())
                &&all[3]<=Integer.toUnsignedLong(actual.maxDescriptorSetStorageImages()),"Descriptor set exceeds actual device type counts");
        for(var stage:List.of(LegacyShaderTranslator.Stage.VERTEX,LegacyShaderTranslator.Stage.FRAGMENT)){
            var count=counts(stage);
            require(count[0]<=Integer.toUnsignedLong(actual.maxPerStageDescriptorUniformBuffers())
                    &&count[1]<=Integer.toUnsignedLong(actual.maxPerStageDescriptorSamplers())
                    &&count[1]<=Integer.toUnsignedLong(actual.maxPerStageDescriptorSampledImages())
                    &&count[2]<=Integer.toUnsignedLong(actual.maxPerStageDescriptorStorageBuffers())
                    &&count[3]<=Integer.toUnsignedLong(actual.maxPerStageDescriptorStorageImages())
                    &&count[0]+count[1]+count[2]+count[3]<=Integer.toUnsignedLong(actual.maxPerStageResources()),"Graphics stage exceeds actual device descriptor limits: "+stage);
            if(stage==LegacyShaderTranslator.Stage.FRAGMENT)require(count[2]+count[3]<=Integer.toUnsignedLong(actual.maxFragmentCombinedOutputResources()),"Fragment storage exceeds actual combined-output limit; caller must additionally validate actual bound color attachments");
        }
    }
    private long[] counts(LegacyShaderTranslator.Stage stage){
        long[] counts=new long[4];
        for(var descriptor:plan.descriptors())if(stage==null||descriptor.stages().contains(stage))counts[switch(descriptor.kind()){
            case UNIFORM_BUFFER->0;case COMBINED_IMAGE_SAMPLER->1;case STORAGE_BUFFER->2;case STORAGE_IMAGE->3;
        }]++;
        return counts;
    }
    /** The layout of every set of {@code plan} that {@link FrameMemory} makes. The caller owns it. */
    static long layoutWithDynamicUniforms(VkDevice device,NativeGraphicsBindings.Plan plan){return layout(device,plan,true);}
    private static long layout(VkDevice device,NativeGraphicsBindings.Plan plan,boolean dynamicUniforms){
        try(MemoryStack stack=MemoryStack.stackPush()){
            var value=stack.callocLong(1);
            var bindings=VkDescriptorSetLayoutBinding.calloc(plan.descriptors().size(),stack);
            for(int i=0;i<plan.descriptors().size();i++){
                var descriptor=plan.descriptors().get(i);
                bindings.get(i).binding(descriptor.binding()).descriptorCount(1).descriptorType(type(descriptor.kind(),dynamicUniforms)).stageFlags(plan.stageFlags(descriptor));
            }
            var layoutInfo=VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default();if(!plan.descriptors().isEmpty())layoutInfo.pBindings(bindings);
            check(vkCreateDescriptorSetLayout(device,layoutInfo,null,value),"create native graphics descriptor layout");
            require(value.get(0)!=VK_NULL_HANDLE,"Created descriptor layout is null");
            return value.get(0);
        }
    }
    private int type(NativeGraphicsBindings.Kind kind){return type(kind,dynamicUniforms);}
    private static int type(NativeGraphicsBindings.Kind kind,boolean dynamicUniforms){
        return dynamicUniforms&&kind==NativeGraphicsBindings.Kind.UNIFORM_BUFFER?VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC:kind.vkDescriptorType();
    }
    private void allocateAndWrite(){
        checkActive();
        try(MemoryStack stack=MemoryStack.stackPush()){
            var value=stack.callocLong(1);
            descriptorLayout=layout(device,plan,dynamicUniforms);
            var totals=new TreeMap<Integer,Integer>();for(var descriptor:plan.descriptors())totals.merge(type(descriptor.kind()),1,Integer::sum);
            var sizes=VkDescriptorPoolSize.calloc(totals.size(),stack);int index=0;
            for(var entry:totals.entrySet())sizes.get(index++).type(entry.getKey()).descriptorCount(entry.getValue());
            var poolInfo=VkDescriptorPoolCreateInfo.calloc(stack).sType$Default().maxSets(1);if(!totals.isEmpty())poolInfo.pPoolSizes(sizes);
            check(vkCreateDescriptorPool(device,poolInfo,null,value),"create native graphics descriptor pool");descriptorPool=value.get(0);
            require(descriptorPool!=VK_NULL_HANDLE,"Created descriptor pool is null");
            check(vkAllocateDescriptorSets(device,VkDescriptorSetAllocateInfo.calloc(stack).sType$Default().descriptorPool(descriptorPool).pSetLayouts(stack.longs(descriptorLayout)),value),"allocate native graphics descriptor set");descriptorSet=value.get(0);
            require(descriptorSet!=VK_NULL_HANDLE,"Allocated descriptor set is null");
            if(plan.descriptors().isEmpty())return;
            var writes=VkWriteDescriptorSet.calloc(plan.descriptors().size(),stack);
            for(int i=0;i<plan.descriptors().size();i++){
                var descriptor=plan.descriptors().get(i);var write=writes.get(i);
                write.sType$Default().dstSet(descriptorSet).dstBinding(descriptor.binding()).descriptorType(type(descriptor.kind())).descriptorCount(1);
                var resource=resources.get(descriptor.name());
                if(resource instanceof BufferResource buffer){
                    var info=VkDescriptorBufferInfo.calloc(1,stack);info.get(0).buffer(buffer.buffer()).offset(buffer.offset()).range(buffer.range());write.pBufferInfo(info);
                }else if(resource instanceof ImageResource image){
                    var info=VkDescriptorImageInfo.calloc(1,stack);info.get(0).imageView(image.view()).sampler(image.sampler()).imageLayout(image.layout());write.pImageInfo(info);
                }else throw new AssertionError("Validated native resource type changed");
            }
            vkUpdateDescriptorSets(device,writes,null);
        }
    }
    /** Handles remain borrowed exports; retaining a long does not extend this owner's lifetime. */
    @Override public long layout(){checkActive();validateAnchors();return descriptorLayout;}
    public long descriptorSet(){checkActive();validateAnchors();return descriptorSet;}
    public NativeGraphicsBindings.Plan plan(){checkThread();return plan;}
    /** The caller owns pipelineLayout/rendering state; no command buffer is ended, executed or submitted here. */
    @Override public void bind(VkCommandBuffer commands,long pipelineLayout){bind(commands,pipelineLayout,null);}
    /** offsets: one per dynamic uniform block, in binding order. */
    void bind(VkCommandBuffer commands,long pipelineLayout,int[] offsets){
        checkActive();Objects.requireNonNull(commands,"commands");require(commands.getDevice()==device&&pipelineLayout!=VK_NULL_HANDLE,"Graphics descriptor command/device/layout mismatch");
        validateAnchors();
        try(MemoryStack stack=MemoryStack.stackPush()){vkCmdBindDescriptorSets(commands,VK_PIPELINE_BIND_POINT_GRAPHICS,pipelineLayout,0,stack.longs(descriptorSet),offsets==null||offsets.length==0?null:stack.ints(offsets));}
    }
    private void validateAnchors(){
        for(var resource:resources.values()){
            if(resource instanceof BufferResource buffer)validateBufferAnchor(buffer);
            else if(resource instanceof ImageResource image)validateImageAnchor(image);
        }
    }
    private static void validateBufferAnchor(BufferResource resource){
        if(resource.lifetimeAnchor() instanceof NativeStorageBuffers.DescriptorRange range){
            require(range.buffer()==resource.buffer()&&range.offset()<=resource.offset()&&resource.capacity()<=range.range()
                    &&resource.range()<=range.range()-resource.offset(),"Native storage descriptor anchor retired or mismatched");
        }else if(resource.lifetimeAnchor() instanceof NativeStorageBuffers.Buffer buffer){
            require(buffer.handle()==resource.buffer()&&resource.capacity()<=buffer.spec().bytes(),"Native storage buffer anchor retired or mismatched");
        }
    }
    private static void validateImageAnchor(ImageResource resource){
        if(resource.lifetimeAnchor() instanceof NativeStorageImages.Image image){
            require(image.view()==resource.view(),"Native image anchor retired or mismatched");
            int features=VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT|VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT;
            require((image.formatFeatureFlags()&features)==features,"Native storage/sampled image lacks its actual required format features");
            var spec=image.spec();var metadata=resource.metadata();
            var dimension=spec.threeDimensional()?NativeGraphicsBindings.Dimension.D3:NativeGraphicsBindings.Dimension.D2;
            require(metadata.dimension()==dimension&&metadata.scalar()==spec.format().scalar&&metadata.format().equals(spec.format().glsl)
                    &&metadata.width()==spec.width()&&metadata.height()==spec.height()&&metadata.depth()==spec.depth()
                    &&metadata.layers()==1&&metadata.samples()==1&&!metadata.depthAspect()&&!metadata.comparisonSampler(),"Native image metadata differs from its actual owned spec");
        }
    }
    /** Queue dependent pipeline destruction before this owner, then the borrowed buffers/views/samplers afterwards. */
    public void retire(){
        checkThread();if(queued)return;checkActive();queued=true;
        try{encoder.queueForDestroy(this);}catch(RuntimeException|Error failure){queued=false;errors.add("Retirement queue: "+failure);throw failure;}
    }
    public boolean retirementQueued(){checkThread();return queued;}
    public boolean destructionCompleted(){checkThread();return queued&&destroyed;}
    public List<String> cleanupErrors(){checkThread();synchronized(errors){return List.copyOf(errors);}}
    @Override public synchronized void destroy(){
        require(queued,"Only the game's queued retirement callback may destroy graphics descriptors");
        if(destructionAttempted)return;destructionAttempted=true;
        if(descriptorPool!=VK_NULL_HANDLE)cleanup("descriptor pool",()->vkDestroyDescriptorPool(device,descriptorPool,null));descriptorPool=0;descriptorSet=0;
        if(descriptorLayout!=VK_NULL_HANDLE)cleanup("descriptor layout",()->vkDestroyDescriptorSetLayout(device,descriptorLayout,null));descriptorLayout=0;
        destroyed=errors.isEmpty();
    }
    private void cleanup(String label,Runnable operation){try{operation.run();}catch(RuntimeException|Error failure){errors.add(label+": "+failure);}}
    private void checkThread(){require(Thread.currentThread()==thread,"Native graphics descriptors are render-thread confined");}
    private void checkActive(){
        checkThread();RenderSystem.assertOnRenderThread();require(!queued&&!destructionAttempted,"Native graphics descriptors are retired");
        require(RendererDiagnostics.borrowedVulkanDevice()==backend&&backend.vkDevice()==device&&backend.createCommandEncoder()==encoder,"Native graphics descriptor game device/encoder changed");
    }
    private static void check(int result,String action){if(result!=VK_SUCCESS)throw new IllegalStateException(action+": VkResult="+result);}
    private static void require(boolean value,String message){if(!value)throw new IllegalStateException(message);}
}
