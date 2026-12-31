package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import dev.unifiedrenderer.resources.FrameChunks;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceProperties;

/**
 * CPU-written data and descriptor sets of the passes of one frame.
 *
 * <p>Data goes into a few large host-visible buffers that are reused once the game has finished the frame that wrote
 * them. Uniform blocks are bound with dynamic offsets, so a descriptor set depends only on the buffer it points at and
 * on its images: a steady scene creates neither buffers nor sets. All calls belong to the render thread.
 */
final class FrameMemory implements AutoCloseable {
    private static final long CHUNK_BYTES = 4L << 20;
    private static final int IDLE_FRAMES = 240;
    private static final int USAGE = GpuBuffer.USAGE_MAP_WRITE | GpuBuffer.USAGE_UNIFORM | GpuBuffer.USAGE_VERTEX
            | GpuBuffer.USAGE_INDEX | GpuBuffer.USAGE_INDIRECT_PARAMETERS | GpuBuffer.USAGE_COPY_SRC;

    /** A range valid until {@link #endFrame()} for recording, and until its frame has finished for the GPU. */
    record Slice(VulkanDevice device, VulkanGpuBuffer buffer, long offset, long size) {
        long handle() { return buffer.vkBuffer(); }
        NativeGraphicsDescriptors.BufferResource uniform() {
            return new NativeGraphicsDescriptors.BufferResource(device.vkDevice(), buffer.vkBuffer(), buffer.size(), offset, size, 1, buffer);
        }
    }

    private record Bound(NativeGraphicsDescriptors set, int[] offsets) implements DescriptorBinding {
        @Override public long layout() { return set.layout(); }
        @Override public void bind(VkCommandBuffer commands, long pipelineLayout) { set.bind(commands, pipelineLayout, offsets); }
    }

    /**
     * The exact objects a set points at. Strong references keep a retired handle from being mistaken for a new object
     * that Vulkan gave the same value.
     */
    private static final class Key {
        private final NativeGraphicsBindings.Plan plan;
        private final Object[] owners;
        private final long[] values;
        private final int hash;

        Key(NativeGraphicsBindings.Plan plan, Object[] owners, long[] values) {
            this.plan = plan;
            this.owners = owners;
            this.values = values;
            int result = System.identityHashCode(plan);
            for (var owner : owners) result = 31 * result + System.identityHashCode(owner);
            hash = 31 * result + Arrays.hashCode(values);
        }

        @Override public int hashCode() { return hash; }
        @Override public boolean equals(Object other) {
            if (!(other instanceof Key key) || key.hash != hash || key.plan != plan || key.owners.length != owners.length) return false;
            for (int i = 0; i < owners.length; i++) if (owners[i] != key.owners[i]) return false;
            return Arrays.equals(values, key.values);
        }
    }

    private static final class Entry {
        final NativeGraphicsDescriptors set;
        long lastFrame;
        Entry(NativeGraphicsDescriptors set) { this.set = set; }
    }

    private final VulkanDevice backend = RendererDiagnostics.borrowedVulkanDevice();
    private final VulkanCommandEncoder encoder = backend.createCommandEncoder();
    private final long uniformAlignment;
    private final FrameChunks<VulkanGpuBuffer> chunks = new FrameChunks<>(CHUNK_BYTES, IDLE_FRAMES,
            bytes -> create("frame data", USAGE, bytes), VulkanGpuBuffer::close);
    /** Open only while their frame is recorded. */
    private final Map<VulkanGpuBuffer, GpuBufferSlice.MappedView> mapped = new IdentityHashMap<>();
    private final List<VulkanGpuBuffer> dedicated = new ArrayList<>();
    private final Map<Key, Entry> sets = new HashMap<>();
    private long frame, setsCreated, setsRetired;
    private boolean closed;

    FrameMemory() {
        try (var stack = MemoryStack.stackPush()) {
            var properties = VkPhysicalDeviceProperties.calloc(stack);
            vkGetPhysicalDeviceProperties(backend.vkDevice().getPhysicalDevice(), properties);
            uniformAlignment = Math.max(16, properties.limits().minUniformBufferOffsetAlignment());
        }
    }

    Slice uniform(byte[] bytes) { return write(bytes, uniformAlignment); }

    /** Vertices or indices. */
    Slice geometry(byte[] bytes) { return write(bytes, 16); }

    /** As {@link #geometry}; {@code evidence} gives the data a buffer of its own that a capture can copy whole. */
    Slice geometry(String name, byte[] bytes, boolean evidence) {
        if (!evidence) return geometry(bytes);
        var buffer = create(name, USAGE, bytes.length);
        dedicated.add(buffer);
        try (var mapping = buffer.map(false, true)) { mapping.data().put(bytes); }
        return new Slice(backend, buffer, 0, bytes.length);
    }

    private Slice write(byte[] bytes, long alignment) {
        var result = allocate(bytes.length, alignment);
        data(result).put(bytes);
        return result;
    }

    Slice allocate(long bytes, long alignment) {
        RenderSystem.assertOnRenderThread();
        var range = chunks.allocate(bytes, alignment);
        return new Slice(backend, range.storage(), range.offset(), bytes);
    }

    /** Little-endian view of {@code slice}; write-only. */
    ByteBuffer data(Slice slice) {
        var view = mapped.computeIfAbsent(slice.buffer(), buffer -> buffer.map(false, true));
        return view.data().slice(Math.toIntExact(slice.offset()), Math.toIntExact(slice.size())).order(ByteOrder.LITTLE_ENDIAN);
    }

    /** The set of {@code plan} with {@code resources}, created on first use. Uniform blocks must come from {@link #uniform}. */
    DescriptorBinding descriptors(NativeGraphicsBindings.Plan plan, Map<String, ? extends NativeGraphicsDescriptors.Resource> resources) {
        var inputs = plan.descriptors();
        var owners = new Object[inputs.size()];
        var values = new long[inputs.size() * 3];
        var offsets = new int[inputs.size()];
        int uniforms = 0;
        for (int i = 0; i < owners.length; i++) {
            var input = inputs.get(i);
            var resource = resources.get(input.name());
            if (resource == null) throw new IllegalStateException("Missing descriptor " + input.name());
            owners[i] = resource.lifetimeAnchor();
            if (resource instanceof NativeGraphicsDescriptors.ImageResource image) {
                values[i * 3] = image.view();
                values[i * 3 + 1] = image.sampler();
                values[i * 3 + 2] = image.layout();
            } else if (resource instanceof NativeGraphicsDescriptors.BufferResource buffer) {
                values[i * 3] = buffer.buffer();
                values[i * 3 + 1] = buffer.range();
                if (input.kind() == NativeGraphicsBindings.Kind.UNIFORM_BUFFER) offsets[uniforms++] = Math.toIntExact(buffer.offset());
                else values[i * 3 + 2] = buffer.offset();
            }
        }
        if (uniforms > 1) throw new IllegalStateException("Dynamic offsets support one uniform block per set");
        var entry = sets.computeIfAbsent(new Key(plan, owners, values), key -> {
            var fixed = new HashMap<String, NativeGraphicsDescriptors.Resource>(resources);
            for (var input : inputs) if (input.kind() == NativeGraphicsBindings.Kind.UNIFORM_BUFFER) {
                var block = (NativeGraphicsDescriptors.BufferResource) resources.get(input.name());
                fixed.put(input.name(), new NativeGraphicsDescriptors.BufferResource(block.device(), block.buffer(), block.capacity(),
                        0, block.range(), block.requiredAlignment(), block.lifetimeAnchor()));
            }
            setsCreated++;
            return new Entry(NativeGraphicsDescriptors.createWithDynamicUniforms(backend, encoder, plan, fixed));
        });
        entry.lastFrame = frame;
        return new Bound(entry.set, Arrays.copyOf(offsets, uniforms));
    }

    /** Call once every pass of the frame is recorded and before the game submits it. */
    void endFrame() {
        unmap();
        dedicated.forEach(VulkanGpuBuffer::close);
        dedicated.clear();
        var finished = chunks.endFrame();
        if (!finished.isEmpty()) encoder.queueForDestroy(() -> chunks.recycle(finished));
        if (++frame % 64 != 0) return;
        sets.values().removeIf(entry -> {
            if (frame - entry.lastFrame < IDLE_FRAMES) return false;
            entry.set.retire();
            setsRetired++;
            return true;
        });
    }

    private void unmap() {
        mapped.values().forEach(GpuBufferSlice.MappedView::close);
        mapped.clear();
    }

    private static VulkanGpuBuffer create(String name, int usage, long bytes) {
        return (VulkanGpuBuffer) RenderSystem.getDevice().createBuffer(() -> "Unified " + name, usage, bytes);
    }

    Map<String, Object> statistics() {
        var usage = chunks.usage();
        return Map.of("chunks", usage.chunks(), "chunkBytes", usage.bytes(), "chunksCreated", usage.created(),
                "chunksReleased", usage.released(), "peakFrameBytes", usage.peakFrameBytes(),
                "descriptorSets", sets.size(), "descriptorSetsCreated", setsCreated, "descriptorSetsRetired", setsRetired);
    }

    /** The game destroys everything after its last submission that uses it. Pipelines built from the sets close first. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        unmap();
        dedicated.forEach(VulkanGpuBuffer::close);
        dedicated.clear();
        sets.values().forEach(entry -> entry.set.retire());
        setsRetired += sets.size();
        sets.clear();
        chunks.close();
    }
}
