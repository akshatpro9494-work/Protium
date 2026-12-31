package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.commands.GpuFence;
import com.mojang.renderpearl.api.device.GpuDevice;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.ResourceSpec;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Explicit exact-format frame resources; ResourceSpec validates formats/byte widths, while routing and initialized contents belong to graph state. No image format is substituted. */
public final class GameFrameResources implements AutoCloseable {
    private static final int USAGE = GpuTexture.USAGE_RENDER_ATTACHMENT | GpuTexture.USAGE_TEXTURE_BINDING
            | GpuTexture.USAGE_COPY_SRC | GpuTexture.USAGE_COPY_DST;
    public record Limits(int maxTextureDimension, long maxImageBytes, int maxResources,
                         int maxPendingRetirements, long logicalByteBudget) {
        public Limits {
            if (maxTextureDimension <= 0 || maxImageBytes <= 0 || logicalByteBudget <= 0)
                throw new IllegalArgumentException("Resource dimensions and byte limits must be positive");
            if (maxResources <= 0 || maxResources > 64 || maxPendingRetirements <= 0 || maxPendingRetirements > 64)
                throw new IllegalArgumentException("Resource and pending-retirement limits must be in [1, 64]");
        }
    }
    /** The images are valid, but there is no room for them at this size. */
    public static final class BudgetExceeded extends IllegalArgumentException {
        BudgetExceeded(String message) { super(message); }
    }
    public static final class AllocationPlan {
        private final List<ResourceSpec> specs;
        private final Limits limits;
        private final long estimatedBytes;
        private AllocationPlan(List<ResourceSpec> specs, Limits limits, long bytes) {
            this.specs = List.copyOf(specs); this.limits = limits; this.estimatedBytes = bytes;
        }
        public List<ResourceSpec> specs() { return specs; }
        public Limits limits() { return limits; }
        public long estimatedBytes() { return estimatedBytes; }
    }
    public static AllocationPlan validatedPlan(List<ResourceSpec> specs, Limits limits) {
        Objects.requireNonNull(specs, "specs"); Objects.requireNonNull(limits, "limits");
        if (specs.isEmpty() || specs.size() > limits.maxResources())
            throw new IllegalArgumentException("Resource count must be in [1, " + limits.maxResources() + "]");
        var sorted = new ArrayList<>(List.copyOf(specs));
        sorted.sort(Comparator.comparing(ResourceSpec::id));
        long bytes = 0; String previous = null;
        try {
            for (ResourceSpec spec : sorted) {
                if (spec.id().equals(previous)) throw new IllegalArgumentException("Duplicate resource ID: " + spec.id());
                previous = spec.id();
                if (spec.width() > limits.maxTextureDimension() || spec.height() > limits.maxTextureDimension())
                    throw new BudgetExceeded("Resource dimensions exceed limit: " + spec.id());
                long imageBytes = spec.estimatedBytes() / spec.physicalSides();
                if (imageBytes > limits.maxImageBytes())
                    throw new BudgetExceeded("Image mip-chain bytes exceed per-image limit: " + spec.id());
                bytes = Math.addExact(bytes, spec.estimatedBytes());
            }
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Aggregate resource bytes overflow signed 64-bit arithmetic", overflow);
        }
        if (bytes > limits.logicalByteBudget()) throw new BudgetExceeded("Resources exceed logical byte budget");
        return new AllocationPlan(sorted, limits, bytes);
    }
    public static long accountedBytesAfterAllocation(long previous, AllocationPlan next) {
        Objects.requireNonNull(next, "next");
        if (previous < 0) throw new IllegalArgumentException("Accounted bytes must not be negative");
        final long result;
        try { result = Math.addExact(previous, next.estimatedBytes()); }
        catch (ArithmeticException overflow) { throw new IllegalArgumentException("Resource accounting overflow", overflow); }
        if (result > next.limits().logicalByteBudget())
            throw new IllegalArgumentException("Active plus retired and replacement resources exceed logical byte budget");
        return result;
    }
    private static final class Images {
        final ResourceSpec spec;
        final GpuTexture[] textures;
        final GpuTextureView[] chainViews;
        final GpuTextureView[][] mipViews;
        Images(ResourceSpec spec) {
            this.spec = spec; textures = new GpuTexture[spec.physicalSides()];
            chainViews = new GpuTextureView[spec.physicalSides()];
            mipViews = new GpuTextureView[spec.physicalSides()][spec.mipLevels()];
        }
    }
    private static final class Generation {
        final AllocationPlan plan;
        final Map<String, Images> images = new LinkedHashMap<>();
        boolean closeAttempted;
        Generation(AllocationPlan plan) { this.plan = plan; }
    }
    private static final class Retired {
        final Generation resources;
        GpuFence fence;
        int stage; // 0 usage completion, 1 first destruction-queue rotation, 2 second rotation, 3 failed.
        Retired(Generation resources, GpuFence fence) { this.resources = resources; this.fence = fence; }
    }
    private final Thread ownerThread;
    private final GpuDevice device;
    private final CommandEncoder encoder;
    private final Limits limits;
    private final List<Retired> retired = new ArrayList<>();
    private final List<String> closeFailures = new ArrayList<>();
    private Generation current;
    private long generation, accountedBytes, completedRetirements;
    private boolean closed;

    public GameFrameResources(GpuDevice device, List<ResourceSpec> specs, Limits limits) {
        RenderSystem.assertOnRenderThread(); ownerThread = Thread.currentThread();
        this.device = Objects.requireNonNull(device, "device");
        if (RenderSystem.tryGetDevice() != device) throw new IllegalArgumentException("The current game-owned device is required");
        encoder = device.createCommandEncoder();
        if (Gpu.vulkan(encoder) == null)
            throw new IllegalArgumentException("Frame resource retirement requires the game Vulkan encoder");
        Objects.requireNonNull(limits, "limits");
        var actual = device.getDeviceInfo().limits();
        this.limits = new Limits(Math.min(limits.maxTextureDimension(), actual.maxTextureSize()),
                Math.min(limits.maxImageBytes(), actual.maxMemoryAllocationSize()), limits.maxResources(),
                limits.maxPendingRetirements(), limits.logicalByteBudget());
        AllocationPlan initial = validatedPlan(specs, this.limits);
        checkBoundary(); current = new Generation(initial); accountedBytes = initial.estimatedBytes();
        try { allocate(current, 0); }
        catch (RuntimeException | LinkageError failure) {
            RuntimeException cleanup = closeGeneration(current);
            if (cleanup != null) failure.addSuppressed(cleanup);
            throw failure;
        }
    }
    public GpuTexture texture(String id, int side) { return image(id, side).textures[side]; }
    public GpuTextureView view(String id, int side, int mip) {
        Images images = image(id, side); images.spec.mipWidth(mip); return images.mipViews[side][mip];
    }
    public GpuTextureView chainView(String id, int side) { return image(id, side).chainViews[side]; }
    public ResourceSpec spec(String id) { checkUsable(); return requireImages(id).spec; }
    public List<ResourceSpec> specs() { checkThread(); return current.plan.specs(); }
    public AllocationPlan plan() { checkThread(); return current.plan; }
    public long generation() { checkThread(); return generation; }
    public long activeLogicalBytes() { checkThread(); return closed ? 0 : current.plan.estimatedBytes(); }
    public long retiredLogicalBytes() { checkThread(); return accountedBytes - activeLogicalBytes(); }
    public long accountedLogicalBytes() { checkThread(); return accountedBytes; }
    public int pendingRetirements() { checkThread(); return retired.size(); }
    public long completedRetirements() { checkThread(); return completedRetirements; }
    public boolean isClosed() { checkThread(); return closed; }
    public List<String> closeFailures() { checkThread(); return List.copyOf(closeFailures); }

    /** Entire-set replacement; callers must reset graph state because all new contents are undefined. */
    public boolean replaceResources(List<ResourceSpec> specs) {
        checkUsable(); AllocationPlan next = validatedPlan(specs, limits);
        if (next.specs().equals(current.plan.specs())) return false;
        checkBoundary();
        if (retired.size() >= limits.maxPendingRetirements())
            throw new IllegalStateException("Pending resource retirement limit reached; poll after normal game submission");
        final long nextGeneration;
        try { nextGeneration = Math.incrementExact(generation); }
        catch (ArithmeticException overflow) { throw new IllegalStateException("Resource generation exhausted", overflow); }
        long nextBytes = accountedBytesAfterAllocation(accountedBytes, next);
        // This fence names the whole current submission, including any initial transitions below.
        GpuFence usageFence = Objects.requireNonNull(encoder.createFence(), "Game returned a null retirement fence");
        Generation replacement = new Generation(next);
        accountedBytes = nextBytes;
        try { allocate(replacement, nextGeneration); }
        catch (RuntimeException | LinkageError failure) {
            // The partial set may have recorded initial transitions. Keep it alive and charged until retirement.
            retired.add(new Retired(replacement, usageFence));
            throw failure;
        }
        Generation previous = current;
        current = replacement; generation = nextGeneration;
        retired.add(new Retired(previous, usageFence));
        return true;
    }

    /** Zero-timeout polling only. Each stage requires a distinct normal game submission to advance. */
    public int pollRetired() {
        checkUsable(); checkBoundary(); int completed = 0;
        for (int i = 0; i < retired.size();) {
            Retired item = retired.get(i);
            if (item.stage == 3) { i++; continue; }
            try {
                if (!item.fence.awaitCompletion(0L)) { i++; continue; }
                item.fence.close(); item.fence = null;
                if (item.stage == 0) {
                    RuntimeException cleanup = closeGeneration(item.resources);
                    if (cleanup != null) { item.stage = 3; throw cleanup; }
                    item.fence = Objects.requireNonNull(encoder.createFence(), "Null first retirement-drain fence");
                    item.stage = 1;
                } else if (item.stage == 1) {
                    item.fence = Objects.requireNonNull(encoder.createFence(), "Null second retirement-drain fence");
                    item.stage = 2;
                } else {
                    accountedBytes = Math.subtractExact(accountedBytes, item.resources.plan.estimatedBytes());
                    retired.remove(i); completed++; completedRetirements++; continue;
                }
                i++;
            } catch (RuntimeException | LinkageError failure) {
                item.stage = 3;
                closeFailures.add("Retirement failed; logical charge retained: " + failure.getClass().getSimpleName() + ": " + failure.getMessage());
                throw failure;
            }
        }
        return completed;
    }
    @Override public void close() {
        checkThread(); if (closed) return; closed = true;
        RuntimeException aggregate = closeGeneration(current);
        for (Retired item : retired) {
            aggregate = combine(aggregate, closeGeneration(item.resources));
            if (item.fence != null) {
                try { item.fence.close(); }
                catch (RuntimeException | LinkageError failure) { aggregate = failure(aggregate, "retirement fence", failure); }
                item.fence = null;
            }
        }
        // Closing does not refund accounting or manufacture a completed retirement.
        if (aggregate != null) throw aggregate;
    }
    private void allocate(Generation resources, long number) {
        for (ResourceSpec spec : resources.plan.specs()) {
            Images images = new Images(spec); resources.images.put(spec.id(), images);
            for (int side = 0; side < spec.physicalSides(); side++) {
                images.textures[side] = Objects.requireNonNull(device.createTexture(
                        "Unified frame " + spec.id() + " generation " + number + " side " + side, USAGE,
                        spec.format(), spec.width(), spec.height(), 1, spec.mipLevels()), "Null game texture");
                for (int mip = 0; mip < spec.mipLevels(); mip++)
                    images.mipViews[side][mip] = Objects.requireNonNull(device.createTextureView(images.textures[side], mip, 1), "Null game mip view");
                images.chainViews[side] = spec.mipLevels() == 1 ? images.mipViews[side][0]
                        : Objects.requireNonNull(device.createTextureView(images.textures[side], 0, spec.mipLevels()), "Null game chain view");
            }
        }
    }
    private RuntimeException closeGeneration(Generation resources) {
        if (resources.closeAttempted) return null;
        resources.closeAttempted = true; RuntimeException aggregate = null;
        Map<GpuTextureView, Boolean> attempted = new IdentityHashMap<>();
        for (Images images : resources.images.values()) {
            for (GpuTextureView[] mipViews : images.mipViews) for (GpuTextureView view : mipViews)
                if (view != null && attempted.put(view, Boolean.TRUE) == null) {
                    try { view.close(); }
                    catch (RuntimeException | LinkageError problem) { aggregate = failure(aggregate, "mip view " + images.spec.id(), problem); }
                }
            for (GpuTextureView view : images.chainViews)
                if (view != null && attempted.put(view, Boolean.TRUE) == null) {
                    try { view.close(); }
                    catch (RuntimeException | LinkageError problem) { aggregate = failure(aggregate, "chain view " + images.spec.id(), problem); }
                }
        }
        for (Images images : resources.images.values()) for (GpuTexture texture : images.textures)
            if (texture != null) {
                try { texture.close(); }
                catch (RuntimeException | LinkageError problem) { aggregate = failure(aggregate, "image " + images.spec.id(), problem); }
            }
        return aggregate;
    }
    private RuntimeException failure(RuntimeException aggregate, String label, Throwable problem) {
        closeFailures.add(label + ": " + problem.getClass().getSimpleName() + ": " + problem.getMessage());
        if (aggregate == null) return new IllegalStateException("Owned frame resource cleanup failed; all wrappers attempted", problem);
        aggregate.addSuppressed(problem); return aggregate;
    }
    private static RuntimeException combine(RuntimeException first, RuntimeException next) {
        if (first == null) return next;
        if (next != null) first.addSuppressed(next);
        return first;
    }
    private Images image(String id, int side) {
        checkUsable(); Images images = requireImages(id);
        if (side < 0 || side >= images.spec.physicalSides()) throw new IllegalArgumentException("Invalid resource side: " + side);
        return images;
    }
    private Images requireImages(String id) {
        Images images = current.images.get(Objects.requireNonNull(id, "resource ID"));
        if (images == null) throw new IllegalArgumentException("Unknown frame resource: " + id);
        return images;
    }
    private void checkThread() {
        if (Thread.currentThread() != ownerThread) throw new IllegalStateException("Frame resources are render-thread confined");
        RenderSystem.assertOnRenderThread();
    }
    private void checkUsable() {
        checkThread(); if (closed) throw new IllegalStateException("Frame resources are closed");
        if (RenderSystem.tryGetDevice() != device || Gpu.vulkan(device.createCommandEncoder()) != Gpu.vulkan(encoder))
            throw new IllegalStateException("The borrowed game device or encoder changed");
    }
    private void checkBoundary() {
        if (Gpu.inPass(encoder))
            throw new IllegalStateException("Frame resource operations require the outside-pass submission boundary");
    }
}
