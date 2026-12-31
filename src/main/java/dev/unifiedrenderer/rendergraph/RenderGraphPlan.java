package dev.unifiedrenderer.rendergraph;

import com.mojang.renderpearl.api.GpuFormat;
import java.util.*;
import java.util.regex.Pattern;

/** Explicit, bounded graphics-pass plan and CPU image-validity state. No shaderpack defaults. */
public final class RenderGraphPlan {
    public static final int MAX_RESOURCES = 64;
    public static final int MAX_PASSES = 256;
    public static final int MAX_COLOR_ATTACHMENTS = 32;
    public static final int MAX_READS = 128;
    private static final Pattern ID = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    public enum HistoryPolicy { TRANSIENT, HISTORY }
    public enum LoadOp { CLEAR, LOAD, DONT_CARE }
    public enum StoreOp { STORE, DISCARD }

    /** Exact supported color/depth formats; color images are paired, depth images have one side. */
    public record ResourceSpec(String id, GpuFormat format, int width, int height, int mipLevels,
                               HistoryPolicy history) {
        public ResourceSpec {
            requireId(id, "resource ID");
            Objects.requireNonNull(format, "format");
            Objects.requireNonNull(history, "history");
            bytesPerPixel(format);
            if (width <= 0 || height <= 0) throw new IllegalArgumentException("Resource dimensions must be positive");
            int maximum = 32 - Integer.numberOfLeadingZeros(Math.max(width, height));
            if (mipLevels <= 0 || mipLevels > maximum)
                throw new IllegalArgumentException("Mip levels must be in [1, " + maximum + "]");
            estimate(format, width, height, mipLevels);
        }
        public boolean isDepth() { return format == GpuFormat.D32_FLOAT; }
        public int physicalSides() { return isDepth() ? 1 : 2; }
        public int mipWidth(int mip) { checkMip(mip); return Math.max(1, width >> mip); }
        public int mipHeight(int mip) { checkMip(mip); return Math.max(1, height >> mip); }
        public long estimatedBytes() { return estimate(format, width, height, mipLevels); }
        private void checkMip(int mip) {
            if (mip < 0 || mip >= mipLevels) throw new IllegalArgumentException("Mip outside resource chain: " + mip);
        }
    }

    public sealed interface ClearValue permits ColorClear, DepthClear { }
    public record ColorClear(float r, float g, float b, float a) implements ClearValue {
        public ColorClear {
            if (!Float.isFinite(r) || !Float.isFinite(g) || !Float.isFinite(b) || !Float.isFinite(a))
                throw new IllegalArgumentException("Color clear components must be finite");
        }
    }
    public record DepthClear(double depth) implements ClearValue {
        public DepthClear {
            if (!Double.isFinite(depth) || depth < 0 || depth > 1)
                throw new IllegalArgumentException("Depth clear must be finite and within [0, 1]");
        }
    }

    /** A single mip view, or WHOLE_CHAIN for a full-chain view requiring every mip initialized. */
    public record Read(String uniform, String resource, int mip) {
        public static final int WHOLE_CHAIN = -1;
        public Read {
            requireId(uniform, "sampler uniform");
            requireId(resource, "read resource");
            if (mip < WHOLE_CHAIN) throw new IllegalArgumentException("Invalid sampled mip: " + mip);
        }
    }

    /**
     * Colors write the alternate physical image; depth writes its only image. LOAD refers to that
     * destination's prior contents. fullCoverage asserts the callback defines every pixel. Publishing
     * is explicit: flip (base mip only), copyToRead (same mip after closing the pass), or neither.
     */
    public record Attachment(String resource, int mip, LoadOp load, StoreOp store, ClearValue clear,
                             boolean fullCoverage, boolean flip, boolean copyToRead) {
        public Attachment {
            requireId(resource, "attachment resource");
            if (mip < 0) throw new IllegalArgumentException("Attachment mip must not be negative");
            Objects.requireNonNull(load, "load");
            Objects.requireNonNull(store, "store");
            if ((load == LoadOp.CLEAR) != (clear != null))
                throw new IllegalArgumentException("CLEAR requires a typed clear value; other loads require null");
            if (flip && copyToRead) throw new IllegalArgumentException("flip and copyToRead are mutually exclusive");
            if (flip && mip != 0) throw new IllegalArgumentException("Whole-image flipping is supported only after base-mip writes");
            if (copyToRead && store != StoreOp.STORE)
                throw new IllegalArgumentException("copyToRead requires STORE");
        }
    }

    /** Color attachment list order is the contiguous fragment output-slot order, starting at zero. */
    public record Pass(String id, List<String> after, List<Read> reads, List<Attachment> colors,
                       Optional<Attachment> depth) {
        public Pass {
            requireId(id, "pass ID");
            after = boundedCopy(after, MAX_PASSES, "dependencies");
            reads = boundedCopy(reads, MAX_READS, "sampled reads");
            colors = boundedCopy(colors, MAX_COLOR_ATTACHMENTS, "color attachments");
            depth = Objects.requireNonNull(depth, "depth");
            // The verified game frontend requires a usable first color slot.
            if (colors.isEmpty()) throw new IllegalArgumentException("A graph pass requires at least color slot zero");
            Set<String> dependencies = new HashSet<>();
            for (String predecessor : after) {
                requireId(predecessor, "dependency ID");
                if (predecessor.equals(id) || !dependencies.add(predecessor))
                    throw new IllegalArgumentException("Self or duplicate dependency: " + predecessor);
            }
            Set<String> uniforms = new HashSet<>();
            for (Read read : reads) if (!uniforms.add(read.uniform()))
                throw new IllegalArgumentException("Duplicate sampler uniform: " + read.uniform());
            Set<String> writes = new HashSet<>();
            for (Attachment attachment : colors) if (!writes.add(attachment.resource()))
                throw new IllegalArgumentException("A pass writes a resource more than once: " + attachment.resource());
            if (depth.isPresent() && !writes.add(depth.orElseThrow().resource()))
                throw new IllegalArgumentException("Depth and color attachment identities overlap");
        }
    }

    public record ResolvedRead(Read read, int side) { }
    public record ResolvedAttachment(Attachment attachment, int side) { }
    public record ResolvedPass(Pass pass, List<ResolvedRead> reads, List<ResolvedAttachment> colors,
                               Optional<ResolvedAttachment> depth) {
        public ResolvedPass { reads = List.copyOf(reads); colors = List.copyOf(colors); }
    }

    private final List<ResourceSpec> resources;
    private final Map<String, ResourceSpec> resourcesById;
    private final Map<String, Integer> resourceIndices;
    private final List<Pass> passes;

    private RenderGraphPlan(List<ResourceSpec> resources, List<Pass> passes) {
        this.resources = List.copyOf(resources);
        Map<String, ResourceSpec> byId = new LinkedHashMap<>();
        Map<String, Integer> indices = new LinkedHashMap<>();
        for (int i = 0; i < resources.size(); i++) {
            ResourceSpec resource = resources.get(i);
            byId.put(resource.id(), resource);
            indices.put(resource.id(), i);
        }
        resourcesById = Collections.unmodifiableMap(byId);
        resourceIndices = Collections.unmodifiableMap(indices);
        this.passes = List.copyOf(passes);
    }

    /** Compile caller-declared dependencies; conflicting accesses must be explicitly ordered. */
    public static RenderGraphPlan compile(List<ResourceSpec> resources, List<Pass> passes) {
        List<ResourceSpec> resourceCopy = boundedCopy(resources, MAX_RESOURCES, "resources");
        List<Pass> passCopy = boundedCopy(passes, MAX_PASSES, "passes");
        if (resourceCopy.isEmpty() || passCopy.isEmpty())
            throw new IllegalArgumentException("A graph requires nonempty resources and passes");
        var resourcesById = new TreeMap<String, ResourceSpec>();
        for (ResourceSpec resource : resourceCopy) if (resourcesById.putIfAbsent(resource.id(), resource) != null)
            throw new IllegalArgumentException("Duplicate resource: " + resource.id());
        var passesById = new TreeMap<String, Pass>();
        for (Pass pass : passCopy) if (passesById.putIfAbsent(pass.id(), pass) != null)
            throw new IllegalArgumentException("Duplicate pass: " + pass.id());
        for (Pass pass : passCopy) validatePass(pass, resourcesById);
        Map<String, Set<String>> following = new TreeMap<>();
        Map<String, Integer> remaining = new HashMap<>();
        for (Pass pass : passCopy) { following.put(pass.id(), new TreeSet<>()); remaining.put(pass.id(), pass.after().size()); }
        for (Pass pass : passCopy) for (String predecessor : pass.after()) {
            if (!passesById.containsKey(predecessor)) throw new IllegalArgumentException("Unknown dependency: " + predecessor);
            following.get(predecessor).add(pass.id());
        }
        PriorityQueue<String> ready = new PriorityQueue<>();
        remaining.forEach((id, count) -> { if (count == 0) ready.add(id); });
        List<Pass> ordered = new ArrayList<>();
        while (!ready.isEmpty()) {
            String id = ready.remove();
            ordered.add(passesById.get(id));
            for (String successor : following.get(id)) {
                int count = remaining.compute(successor, (ignored, value) -> Objects.requireNonNull(value) - 1);
                if (count == 0) ready.add(successor);
            }
        }
        if (ordered.size() != passCopy.size()) throw new IllegalArgumentException("Pass dependencies contain a cycle");
        Map<String, Set<String>> descendants = new HashMap<>();
        for (int i = ordered.size() - 1; i >= 0; i--) {
            String id = ordered.get(i).id();
            Set<String> reachable = new HashSet<>();
            for (String direct : following.get(id)) { reachable.add(direct); reachable.addAll(descendants.get(direct)); }
            descendants.put(id, reachable);
        }
        for (int i = 0; i < ordered.size(); i++) for (int j = i + 1; j < ordered.size(); j++) {
            Pass first = ordered.get(i), second = ordered.get(j);
            if (conflicts(first, second) && !descendants.get(first.id()).contains(second.id()))
                throw new IllegalArgumentException("Conflicting resource accesses require an explicit dependency path: "
                        + first.id() + " / " + second.id());
        }
        return new RenderGraphPlan(new ArrayList<>(resourcesById.values()), ordered);
    }

    private static void validatePass(Pass pass, Map<String, ResourceSpec> resources) {
        for (Read read : pass.reads()) {
            ResourceSpec resource = lookup(resources, read.resource());
            if (read.mip() != Read.WHOLE_CHAIN) resource.checkMip(read.mip());
        }
        List<Attachment> attachments = new ArrayList<>(pass.colors());
        pass.depth().ifPresent(attachments::add);
        int width = -1, height = -1;
        for (Attachment attachment : attachments) {
            ResourceSpec resource = lookup(resources, attachment.resource());
            resource.checkMip(attachment.mip());
            boolean depthAttachment = pass.depth().isPresent() && attachment == pass.depth().orElseThrow();
            if (resource.isDepth() != depthAttachment)
                throw new IllegalArgumentException("Color/depth attachment kind does not match resource: " + resource.id());
            if (resource.isDepth() && (attachment.flip() || attachment.copyToRead()))
                throw new IllegalArgumentException("Depth has one side and cannot flip or copyToRead");
            if (attachment.clear() != null && (resource.isDepth() != (attachment.clear() instanceof DepthClear)))
                throw new IllegalArgumentException("Clear type does not match resource: " + resource.id());
            int attachmentWidth = resource.mipWidth(attachment.mip());
            int attachmentHeight = resource.mipHeight(attachment.mip());
            if (width < 0) { width = attachmentWidth; height = attachmentHeight; }
            else if (width != attachmentWidth || height != attachmentHeight)
                throw new IllegalArgumentException("All selected attachment mip extents must match in pass " + pass.id());
        }
    }

    private static boolean conflicts(Pass first, Pass second) {
        Set<String> firstWrites = writes(first), secondWrites = writes(second);
        Set<String> firstAccesses = new HashSet<>(firstWrites), secondAccesses = new HashSet<>(secondWrites);
        for (Read read : first.reads()) firstAccesses.add(read.resource());
        for (Read read : second.reads()) secondAccesses.add(read.resource());
        return !Collections.disjoint(firstWrites, secondAccesses) || !Collections.disjoint(secondWrites, firstAccesses);
    }
    private static Set<String> writes(Pass pass) {
        Set<String> result = new HashSet<>();
        for (Attachment attachment : pass.colors()) result.add(attachment.resource());
        pass.depth().ifPresent(attachment -> result.add(attachment.resource()));
        return result;
    }

    public List<ResourceSpec> resources() { return resources; }
    public List<Pass> passes() { return passes; }
    public ResourceSpec resource(String id) { return lookup(resourcesById, id); }
    public FrameState newFrameState() { return new FrameState(this); }

    /** Opaque single-use preflight token; callers may inspect only the immutable resolved passes. */
    public static final class PreparedFrame {
        private final FrameState owner;
        private final long revision;
        private final Contents result;
        private final List<ResolvedPass> passes;
        private PreparedFrame(FrameState owner, long revision, Contents result, List<ResolvedPass> passes) {
            this.owner = owner; this.revision = revision; this.result = result; this.passes = List.copyOf(passes);
        }
        public List<ResolvedPass> passes() { return passes; }
    }

    private static final class Contents {
        final int[] readSides;
        final boolean[][][] initialized;
        Contents(RenderGraphPlan plan) {
            readSides = new int[plan.resources.size()];
            initialized = new boolean[plan.resources.size()][][];
            for (int i = 0; i < initialized.length; i++) {
                ResourceSpec resource = plan.resources.get(i);
                initialized[i] = new boolean[resource.physicalSides()][resource.mipLevels()];
            }
        }
        Contents(Contents original) {
            readSides = original.readSides.clone();
            initialized = new boolean[original.initialized.length][][];
            for (int resource = 0; resource < initialized.length; resource++) {
                initialized[resource] = new boolean[original.initialized[resource].length][];
                for (int side = 0; side < initialized[resource].length; side++)
                    initialized[resource][side] = original.initialized[resource][side].clone();
            }
        }
    }

    /** CPU validity/routing state; metadata becomes current only after complete successful recording. */
    public static final class FrameState {
        private final RenderGraphPlan plan;
        private final Thread ownerThread = Thread.currentThread();
        private Contents current;
        private PreparedFrame pending;
        private long revision, completedFrames;
        private FrameState(RenderGraphPlan plan) { this.plan = plan; current = new Contents(plan); }

        /** Validates all reads/loads and feedback before the runtime records any graph command. */
        public PreparedFrame prepareFrame() {
            requireIdle();
            if (completedFrames == Long.MAX_VALUE) throw new IllegalStateException("Frame count exhausted");
            Contents candidate = new Contents(current);
            for (int i = 0; i < plan.resources.size(); i++) if (plan.resources.get(i).history() == HistoryPolicy.TRANSIENT) {
                candidate.readSides[i] = 0;
                for (boolean[] side : candidate.initialized[i]) Arrays.fill(side, false);
            }
            List<ResolvedPass> resolved = new ArrayList<>();
            for (Pass pass : plan.passes) resolved.add(resolve(pass, candidate));
            pending = new PreparedFrame(this, revision, candidate, resolved);
            return pending;
        }

        public void completeFrame(PreparedFrame frame) {
            requirePending(frame);
            current = frame.result;
            completedFrames++;
            pending = null;
            revision++;
        }

        /** Partial GPU recording cannot be undone; all content validity and routes are reset. */
        public void abortFrame(PreparedFrame frame) {
            requirePending(frame);
            current = new Contents(plan);
            pending = null;
            revision++;
        }

        /** For an actual full clear/upload performed externally, never an implicit initial value. */
        public void markInitialized(String resource, int side, int mip) {
            requireIdle();
            int index = resourceIndex(resource);
            checkSubresource(index, side, mip);
            invalidateDescendants(current, index, side, mip);
            current.initialized[index][side][mip] = true;
            revision++;
        }

        /** Replacement has undefined contents; no old history survives a metadata reset. */
        public void reset() {
            requireIdle();
            current = new Contents(plan);
            revision++;
        }
        public int readSide(String resource) { checkThread(); return current.readSides[resourceIndex(resource)]; }
        public boolean isInitialized(String resource, int side, int mip) {
            checkThread(); int index = resourceIndex(resource); checkSubresource(index, side, mip);
            return current.initialized[index][side][mip];
        }
        public long completedFrames() { checkThread(); return completedFrames; }
        public RenderGraphPlan plan() { checkThread(); return plan; }

        private ResolvedPass resolve(Pass pass, Contents state) {
            List<ResolvedRead> reads = new ArrayList<>();
            for (Read read : pass.reads()) {
                int index = resourceIndex(read.resource()), side = state.readSides[index];
                if (read.mip() == Read.WHOLE_CHAIN) {
                    for (int mip = 0; mip < plan.resources.get(index).mipLevels(); mip++)
                        requireInitialized(state, index, side, mip, pass.id(), "sample whole chain");
                } else requireInitialized(state, index, side, read.mip(), pass.id(), "sample");
                reads.add(new ResolvedRead(read, side));
            }
            List<ResolvedAttachment> colors = new ArrayList<>();
            for (Attachment attachment : pass.colors()) colors.add(resolveAttachment(pass, attachment, reads, state));
            Optional<ResolvedAttachment> depth = pass.depth().map(attachment -> resolveAttachment(pass, attachment, reads, state));
            // Do not mutate routing until every attachment's read/load/feedback checks have succeeded.
            for (ResolvedAttachment color : colors) applyWrite(color, state);
            depth.ifPresent(attachment -> applyWrite(attachment, state));
            return new ResolvedPass(pass, reads, colors, depth);
        }

        private ResolvedAttachment resolveAttachment(Pass pass, Attachment attachment, List<ResolvedRead> reads,
                                                     Contents state) {
            int index = resourceIndex(attachment.resource());
            ResourceSpec resource = plan.resources.get(index);
            int side = resource.isDepth() ? 0 : state.readSides[index] ^ 1;
            for (ResolvedRead read : reads) if (read.read().resource().equals(resource.id()) && read.side() == side)
                throw new IllegalStateException("Pass " + pass.id() + " samples its writable physical image: " + resource.id());
            if (attachment.load() == LoadOp.LOAD)
                requireInitialized(state, index, side, attachment.mip(), pass.id(), "load destination");
            boolean defined = attachment.load() != LoadOp.DONT_CARE || attachment.fullCoverage();
            if (attachment.copyToRead() && !defined)
                throw new IllegalStateException("copyToRead needs a fully defined stored mip in pass " + pass.id());
            return new ResolvedAttachment(attachment, side);
        }

        private void applyWrite(ResolvedAttachment resolved, Contents state) {
            Attachment attachment = resolved.attachment();
            int index = resourceIndex(attachment.resource()), side = resolved.side(), mip = attachment.mip();
            boolean initialized = attachment.store() == StoreOp.STORE
                    && (attachment.load() != LoadOp.DONT_CARE || attachment.fullCoverage());
            invalidateDescendants(state, index, side, mip);
            state.initialized[index][side][mip] = initialized;
            if (attachment.flip()) state.readSides[index] = side;
            else if (attachment.copyToRead()) {
                int readSide = state.readSides[index];
                invalidateDescendants(state, index, readSide, mip);
                state.initialized[index][readSide][mip] = true;
            }
        }

        private void requireInitialized(Contents state, int index, int side, int mip, String pass, String operation) {
            if (!state.initialized[index][side][mip])
                throw new IllegalStateException("Pass " + pass + " cannot " + operation + " uninitialized "
                        + plan.resources.get(index).id() + " side " + side + " mip " + mip);
        }
        private int resourceIndex(String id) {
            Objects.requireNonNull(id, "resource");
            Integer index = plan.resourceIndices.get(id);
            if (index == null) throw new IllegalArgumentException("Unknown graph resource: " + id);
            return index;
        }
        private void checkSubresource(int index, int side, int mip) {
            ResourceSpec resource = plan.resources.get(index);
            if (side < 0 || side >= resource.physicalSides()) throw new IllegalArgumentException("Invalid physical side: " + side);
            resource.checkMip(mip);
        }
        private void checkThread() {
            if (Thread.currentThread() != ownerThread)
                throw new IllegalStateException("Frame metadata is confined to its creating thread");
        }
        private void requireIdle() {
            checkThread();
            if (pending != null) throw new IllegalStateException("A prepared frame must be completed or aborted first");
        }
        private void requirePending(PreparedFrame frame) {
            checkThread();
            Objects.requireNonNull(frame, "frame");
            if (frame.owner != this || pending != frame || frame.revision != revision)
                throw new IllegalStateException("Prepared frame is stale, foreign or already consumed");
        }
    }

    private static void invalidateDescendants(Contents state, int resource, int side, int mip) {
        for (int descendant = mip + 1; descendant < state.initialized[resource][side].length; descendant++)
            state.initialized[resource][side][descendant] = false;
    }
    public static int bytesPerPixel(GpuFormat format) {
        Objects.requireNonNull(format, "format");
        return switch (format) {
            case R8_UNORM -> 1;
            case RGBA8_UNORM, RGBA8_SNORM, RG11B10_FLOAT, D32_FLOAT -> 4;
            case RGBA16_FLOAT, RGBA16_UNORM -> 8;
            case RGBA32_FLOAT -> 16;
            default -> throw new IllegalArgumentException("Unsupported graph resource format: " + format);
        };
    }
    private static long estimate(GpuFormat format, int width, int height, int levels) {
        try {
            long total = 0;
            for (int mip = 0; mip < levels; mip++) {
                long pixels = Math.multiplyExact((long) Math.max(1, width >> mip), Math.max(1, height >> mip));
                total = Math.addExact(total, Math.multiplyExact(pixels, bytesPerPixel(format)));
            }
            return Math.multiplyExact(total, format == GpuFormat.D32_FLOAT ? 1L : 2L);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("Resource logical byte estimate overflows signed 64-bit arithmetic", overflow);
        }
    }
    private static ResourceSpec lookup(Map<String, ResourceSpec> resources, String id) {
        Objects.requireNonNull(id, "resource");
        ResourceSpec resource = resources.get(id);
        if (resource == null) throw new IllegalArgumentException("Unknown graph resource: " + id);
        return resource;
    }
    private static <T> List<T> boundedCopy(List<T> values, int maximum, String label) {
        Objects.requireNonNull(values, label);
        if (values.size() > maximum) throw new IllegalArgumentException("Too many " + label + ": maximum " + maximum);
        return List.copyOf(values);
    }
    private static String requireId(String value, String label) {
        Objects.requireNonNull(value, label);
        if (!ID.matcher(value).matches()) throw new IllegalArgumentException("Invalid " + label + ": " + value);
        return value;
    }
}
