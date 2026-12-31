package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.unifiedrenderer.shader.runtime.PackStoragePlan;
import org.lwjgl.vulkan.VkCommandBuffer;
import java.util.*;

/** Entire declared storage set on the existing device. No own submit, implicit resize or pack draw. */
public final class PackStorageResources {
    /**
     * What a pack buffer holds under Iris before anything writes to it. Iris clears to a signed byte zero in an R8 format,
     * and the reference driver converts that to 1/255, so every byte is 1. The pack reads faces it never wrote.
     */
    private static final int IRIS_BUFFER_FILL=0x01010101;
    private final Thread thread=Thread.currentThread();
    private final PackStoragePlan.Plan plan;
    private final VulkanDevice backend;
    private final VulkanCommandEncoder encoder;
    private final long nativeByteBudget;
    private final Map<String,NativeStorageImages.Image> images=new TreeMap<>();
    private final Map<Integer,NativeStorageBuffers.Buffer> buffers=new TreeMap<>();
    private final Map<String,String> sampledImages=new TreeMap<>();
    private final Map<String,NativeStorageImages.Spec> imageSpecs;
    private final Map<Integer,NativeStorageBuffers.Spec> bufferSpecs;
    private final Map<String,NativeStorageImages.Image> imageView=Collections.unmodifiableMap(images);
    private final Map<Integer,NativeStorageBuffers.Buffer> bufferView=Collections.unmodifiableMap(buffers);
    private final List<String> failures=new ArrayList<>();
    private NativeStorageImages imageOwner;
    private NativeStorageBuffers bufferOwner;
    private Retirement retirement;
    private VkCommandBuffer pending;
    private boolean pendingInitial,initialized,poisoned,retired;
    private long imageCharge,bufferCharge,completedFrameClears;

    /** Preflight the entire immutable declaration set before the first native image/buffer allocation. */
    public PackStorageResources(PackStoragePlan.Plan plan,VulkanDevice backend,VulkanCommandEncoder encoder,long combinedNativeByteBudget) {
        this.plan=Objects.requireNonNull(plan,"plan");this.backend=Objects.requireNonNull(backend,"backend");this.encoder=Objects.requireNonNull(encoder,"encoder");
        if(combinedNativeByteBudget<=0)throw new IllegalArgumentException("Combined native storage byte budget must be positive");
        nativeByteBudget=combinedNativeByteBudget;
        if(!plan.supported())throw new IllegalArgumentException("Pack storage declarations are not supported: "+plan.issues());
        // A public DTO cannot bypass parsing/bounds by fabricating an empty issue list or byte totals.
        PackStoragePlan.Plan verified=PackStoragePlan.compile(plan.declarations(),plan.viewportWidth(),plan.viewportHeight());
        if(!verified.equals(plan))throw new IllegalArgumentException("Storage plan does not match its effective declaration proof");
        if(plan.images().isEmpty())throw new IllegalArgumentException("Managed storage append currently requires at least one custom image");
        long logicalMinimum=Math.addExact(plan.imageLogicalBytes(),plan.fixedBufferBytes());
        if(logicalMinimum>combinedNativeByteBudget)throw new IllegalArgumentException("Whole storage set exceeds combined native budget even before native padding");
        var imageSpecs=new TreeMap<String,NativeStorageImages.Spec>();
        for(var entry:plan.images().entrySet()) {
            var declared=entry.getValue();
            var format=NativeStorageImages.Format.valueOf(declared.format().name());
            var spec=new NativeStorageImages.Spec(format,declared.width(),declared.height(),declared.depth(),declared.threeDimensional());
            if(spec.logicalBytes()!=declared.logicalBytes())throw new IllegalArgumentException("Native image logical bytes differ from declared format/extent");
            imageSpecs.put(entry.getKey(),spec);
            declared.samplerName().ifPresent(name->sampledImages.put(name,declared.name()));
        }
        var bufferSpecs=new TreeMap<Integer,NativeStorageBuffers.Spec>();
        for(var entry:plan.buffers().entrySet()) {
            var declared=entry.getValue();
            if(declared.relative()||declared.initializerResource().isPresent())throw new IllegalArgumentException("Only fixed SSBO byte declarations without initializer resources can be allocated");
            bufferSpecs.put(entry.getKey(),new NativeStorageBuffers.Spec(declared.declaredBytes()));
        }
        this.imageSpecs=Collections.unmodifiableMap(imageSpecs);this.bufferSpecs=Collections.unmodifiableMap(bufferSpecs);
        checkActive();
        try {
            // Reserve at least all declared SSBO bytes while image allocations discover native padding.
            long imageBudget=Math.subtractExact(combinedNativeByteBudget,plan.fixedBufferBytes());
            imageOwner=new NativeStorageImages(backend,encoder,imageBudget);
            for(var entry:imageSpecs.entrySet())images.put(entry.getKey(),imageOwner.create(entry.getValue()));
            imageCharge=imageOwner.chargedAllocationBytes();
            if(!bufferSpecs.isEmpty()) {
                long remaining=Math.subtractExact(combinedNativeByteBudget,imageCharge);
                if(remaining<plan.fixedBufferBytes())throw new IllegalStateException("Native image padding leaves insufficient fixed SSBO budget");
                bufferOwner=new NativeStorageBuffers(backend,encoder,remaining);
                for(var entry:bufferSpecs.entrySet())buffers.put(entry.getKey(),bufferOwner.create(entry.getValue()));
                bufferCharge=bufferOwner.chargedAllocationBytes();
            }
            if(Math.addExact(imageCharge,bufferCharge)>nativeByteBudget)throw new IllegalStateException("Combined native storage charge exceeded budget");
        } catch(RuntimeException|LinkageError|AssertionError failure) {
            poisoned=true;
            snapshotCharges();
            retirement=new Retirement(imageOwner,bufferOwner,failures);
            retirement.queue();retired=true;
            throw new CreationFailure("Whole pack storage allocation failed; partial resources queued through the game",failure,retirement);
        }
    }

    /** Initial definition of ALL images and fixed SSBOs, exactly once; not yet publishable handles. */
    public void recordInitialClear(VkCommandBuffer commands) {
        checkActive();require(!initialized&&pending==null,"Storage initialization already recorded or completed");
        start(commands,true);
        try {
            for(var image:images.values())imageOwner.clearZero(commands,image);
            if(bufferOwner!=null)for(var buffer:buffers.values())bufferOwner.fill(commands,buffer,IRIS_BUFFER_FILL);
        } catch(RuntimeException|LinkageError|AssertionError failure){poison(failure);throw failure;}
    }
    /** Caller invokes once at an actual pack frame boundary; persistent images and ALL SSBOs retain contents. */
    public void recordFrameClear(VkCommandBuffer commands) {
        checkActive();require(initialized&&pending==null,"Initial storage definition must be appended before a frame boundary");
        start(commands,false);
        try {
            for(var entry:images.entrySet()) {
                if(plan.images().get(entry.getKey()).clearEveryFrame())imageOwner.clearZero(commands,entry.getValue());
                else imageOwner.prepareCompute(commands,entry.getValue());
            }
            if(bufferOwner!=null)for(var buffer:buffers.values())bufferOwner.prepareCompute(commands,buffer);
        } catch(RuntimeException|LinkageError|AssertionError failure){poison(failure);throw failure;}
    }
    private void start(VkCommandBuffer commands,boolean initial) {
        Objects.requireNonNull(commands,"commands");require(commands.getDevice()==backend.vkDevice(),"Storage command buffer belongs to another game device");
        pending=commands;pendingInitial=initial;
    }
    /** Ends/appends only the matching transient CB to the existing encoder, then commits buffer state. */
    public void append(VkCommandBuffer commands) {
        checkActive();require(pending!=null&&pending==commands,"No matching complete storage recording to append");
        try {
            imageOwner.append(commands);
            if(bufferOwner!=null)bufferOwner.completeAppend(commands);
            if(pendingInitial)initialized=true;else completedFrameClears=Math.incrementExact(completedFrameClears);
            pending=null;pendingInitial=false;
        } catch(RuntimeException|LinkageError|AssertionError failure){poison(failure);throw failure;}
    }
    /** Explicit failure path if caller abandons additional copy/compute recording after our clears. */
    public void abortRecording() {checkActive();require(pending!=null,"No pending managed storage recording");poison(new IllegalStateException("Caller abandoned storage recording"));}
    private void poison(Throwable failure) {
        poisoned=true;failures.add("Recording poisoned: "+failure.getClass().getSimpleName()+": "+failure.getMessage());
        if(imageOwner!=null)try{imageOwner.abortRecording();}catch(RuntimeException|LinkageError cleanup){failures.add("Image abort: "+cleanup);}
        if(bufferOwner!=null)try{bufferOwner.abortRecording();}catch(RuntimeException|LinkageError cleanup){failures.add("Buffer abort: "+cleanup);}
    }
    private void snapshotCharges() {
        if(imageOwner!=null)try{imageCharge=imageOwner.chargedAllocationBytes();}catch(RuntimeException|LinkageError failure){failures.add("Image charge snapshot: "+failure);}
        if(bufferOwner!=null)try{bufferCharge=bufferOwner.chargedAllocationBytes();}catch(RuntimeException|LinkageError failure){failures.add("Buffer charge snapshot: "+failure);}
    }

    /** Borrowed recording-only owner. Never allocate/create/retire through this accessor. */
    public NativeStorageImages imageOwner(){checkRecordingAccess();return imageOwner;}
    /** Borrowed recording-only owner, null for plans with no SSBO. Never create/retire through this accessor. */
    public NativeStorageBuffers bufferOwner(){checkRecordingAccess();return bufferOwner;}
    /** Raw owned objects for initialization readback recording; named shader handle exports remain gated. */
    public Map<String,NativeStorageImages.Image> imagesByName(){checkRecordingAccess();return imageView;}
    public Map<Integer,NativeStorageBuffers.Buffer> buffersByBinding(){checkRecordingAccess();return bufferView;}
    public long imageView(String imageName){checkPublished();return requireImage(imageName).view();}
    public long samplerView(String samplerName){checkPublished();String id=sampledImages.get(Objects.requireNonNull(samplerName));if(id==null)throw new IllegalArgumentException("Unknown declared storage sampler: "+samplerName);return requireImage(id).view();}
    public NativeStorageBuffers.DescriptorRange bufferDescriptor(int binding){checkPublished();var buffer=buffers.get(binding);if(buffer==null)throw new IllegalArgumentException("Unknown declared SSBO binding: "+binding);return buffer.descriptor();}
    private NativeStorageImages.Image requireImage(String name){var image=images.get(Objects.requireNonNull(name));if(image==null)throw new IllegalArgumentException("Unknown declared storage image: "+name);return image;}
    public PackStoragePlan.Plan plan(){checkThread();return plan;}
    public Map<String,NativeStorageImages.Spec> imageSpecs(){checkThread();return imageSpecs;}
    public Map<Integer,NativeStorageBuffers.Spec> bufferSpecs(){checkThread();return bufferSpecs;}
    public boolean initialized(){checkThread();return initialized&&!poisoned&&!retired;}
    public long completedFrameClears(){checkThread();return completedFrameClears;}
    public long chargedAllocationBytes(){checkThread();return Math.addExact(imageCharge,bufferCharge);}
    public long imageAllocationBytes(){checkThread();return imageCharge;}
    public long bufferAllocationBytes(){checkThread();return bufferCharge;}
    public long nativeByteBudget(){return nativeByteBudget;}
    /** Queues actual Vulkan destruction on the game's existing encoder; never waits or submits. */
    public void retire(){
        checkThread();if(retired)return;
        if(pending!=null&&!poisoned)poison(new IllegalStateException("Retired with an abandoned pending recording"));
        retirement=new Retirement(imageOwner,bufferOwner,failures);retirement.queue();retired=true;
    }
    public boolean destructionCompleted(){checkThread();return retired&&retirement!=null&&retirement.destructionCompleted();}
    public List<String> cleanupErrors(){checkThread();return retirement==null?List.copyOf(failures):retirement.cleanupErrors();}
    private void checkRecordingAccess(){checkActive();require(initialized||pendingInitial,"Record complete initial clears before accessing storage for readback");}
    private void checkPublished(){checkActive();require(initialized,"Storage shader handles require successful initial append/commit");}
    private void checkActive(){checkThread();RenderSystem.assertOnRenderThread();require(!retired&&!poisoned,"Managed pack storage is retired or poisoned");require(RendererDiagnostics.borrowedVulkanDevice()==backend&&backend.createCommandEncoder()==encoder,"Managed storage game device/encoder changed");}
    private void checkThread(){if(Thread.currentThread()!=thread)throw new IllegalStateException("Managed pack storage is render-thread confined");}
    private static void require(boolean value,String reason){if(!value)throw new IllegalStateException(reason);}

    /** Preserves partial owner references even when a constructor throws, so cleanup can be observed. */
    public static final class CreationFailure extends IllegalStateException {
        private static final long serialVersionUID=1L;
        private final transient Retirement retirement;
        private CreationFailure(String message,Throwable cause,Retirement retirement){super(message,cause);this.retirement=retirement;}
        public Retirement retirement(){return retirement;}
    }
    public static final class Retirement {
        private final NativeStorageImages images;private final NativeStorageBuffers buffers;
        private final List<String> failures;private boolean queued;
        private Retirement(NativeStorageImages images,NativeStorageBuffers buffers,List<String> failures){this.images=images;this.buffers=buffers;this.failures=failures;}
        private void queue(){
            if(queued)return;queued=true;
            if(images!=null)try{images.retire();}catch(RuntimeException|LinkageError failure){failures.add("Image retirement: "+failure);}
            if(buffers!=null)try{buffers.retire();}catch(RuntimeException|LinkageError failure){failures.add("Buffer retirement: "+failure);}
        }
        public boolean destructionCompleted(){return queued&&(images==null||images.destructionCompleted())&&(buffers==null||buffers.destructionCompleted());}
        public List<String> cleanupErrors(){var result=new ArrayList<>(failures);if(images!=null)result.addAll(images.cleanupErrors());if(buffers!=null)result.addAll(buffers.cleanupErrors());return List.copyOf(result);}
    }
}