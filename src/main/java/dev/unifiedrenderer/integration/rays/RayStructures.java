package dev.unifiedrenderer.integration.rays;

import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import dev.unifiedrenderer.platform.VulkanDiagnostics;
import dev.unifiedrenderer.resources.PagedGeometryArena;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.VkAccelerationStructureBuildGeometryInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildRangeInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureBuildSizesInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureCreateInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureDeviceAddressInfoKHR;
import org.lwjgl.vulkan.VkAccelerationStructureGeometryKHR;
import org.lwjgl.vulkan.VkCommandBuffer;
import org.lwjgl.vulkan.VkCopyAccelerationStructureInfoKHR;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructurePropertiesKHR;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkQueryPoolCreateInfo;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;

import static org.lwjgl.vulkan.KHRAccelerationStructure.*;
import static org.lwjgl.vulkan.VK12.*;

/**
 * Structures that the ray tracing cores search: one for each {@link Part}, and one over all parts in place. Parts are made of
 * quads whose corners are only needed while they are built. A finished part is copied together, which takes
 * about half of the memory. All calls belong to the render thread.
 */
final class RayStructures implements AutoCloseable {
    static final int CORNER_BYTES = 3 * Float.BYTES, QUAD_BYTES = 4 * CORNER_BYTES;
    /** More than the driver asks for; the rest of a frame's parts waits if it should ask for more. */
    private static final int SCRATCH_OF_QUAD = 512;
    /** The most of one frame. */
    static final int BUILD_PARTS = 512;
    private static final int UNIT = 256, SLOTS = 4, INSTANCE_BYTES = 64;
    private static final long PAGE_UNITS = (16L << 20) / UNIT;
    private static final int PART_FLAGS = VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR | VK_BUILD_ACCELERATION_STRUCTURE_ALLOW_COMPACTION_BIT_KHR;

    /** The card is full. Nothing of the frame's commands may run then. */
    static final class NoRoom extends RuntimeException {}

    /** Quads whose corners start at an address. {@code opaque} surfaces end a ray without asking the shader. */
    record Stretch(long corners, int quads, boolean opaque) {}

    /** One searchable part, placed at whole blocks. */
    static final class Part {
        final int x, y, z;
        private PagedGeometryArena<RayBuffer> arena;
        private PagedGeometryArena.Slot<RayBuffer> slot;
        private long handle, address;
        private boolean gone;

        Part(int x, int y, int z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        boolean built() { return handle != 0; }
    }

    /** Parts whose final size the GPU tells once it has built them. */
    private static final class Batch {
        final int pool;
        final List<Part> parts;
        boolean finished;

        Batch(int pool, List<Part> parts) {
            this.pool = pool;
            this.parts = parts;
        }
    }

    private final VkDevice device;
    private final VulkanCommandEncoder encoder;
    private final PagedGeometryArena<RayBuffer> fresh, kept;
    private final RayBuffer indices, scratch;
    private final long scratchAlignment;
    private final long[] pools = new long[SLOTS];
    private final ArrayDeque<Integer> freePools = new ArrayDeque<>();
    private final ArrayDeque<Batch> batches = new ArrayDeque<>();
    private final List<Part> parts = new ArrayList<>();
    /** Places that the GPU has finished with. */
    private final List<Runnable> reusable = new ArrayList<>();
    private RayBuffer top, instances;
    private long topHandle, topAddress, topCapacity;
    private int instanceSlot, originX, originY, originZ;
    /** For the descriptions of a frame's builds, which are too many for the stack of the thread. */
    private final MemoryStack descriptions = MemoryStack.create(1 << 20);
    private boolean moved, closed;
    private long built, builtQuads, compacted, bytes, tops, objects;

    /** @param quads the most of one frame
     *  @param fits  whether the card has room for so many bytes; without room {@link #build} throws */
    RayStructures(VkDevice device, VulkanCommandEncoder encoder, int quads, LongPredicate fits) {
        this.device = device;
        this.encoder = encoder;
        fresh = arena(fits);
        kept = arena(fits);
        indices = new RayBuffer(device, (long) quads * 6 * Integer.BYTES, true);
        scratch = new RayBuffer(device, Math.max(4L << 20, (long) quads * SCRATCH_OF_QUAD), false);
        var data = indices.data(0, indices.bytes);
        // The two triangles that the rasterizer draws.
        for (int quad = 0; quad < quads; quad++) for (int corner : new int[]{0, 1, 2, 2, 3, 0}) data.putInt(quad * 4 + corner);
        try (var stack = MemoryStack.stackPush()) {
            var limits = VkPhysicalDeviceAccelerationStructurePropertiesKHR.calloc(stack).sType$Default();
            vkGetPhysicalDeviceProperties2(device.getPhysicalDevice(), VkPhysicalDeviceProperties2.calloc(stack).sType$Default().pNext(limits.address()));
            scratchAlignment = limits.minAccelerationStructureScratchOffsetAlignment();
            var handle = stack.mallocLong(1);
            for (int i = 0; i < SLOTS; i++) {
                VulkanDiagnostics.check(vkCreateQueryPool(device, VkQueryPoolCreateInfo.calloc(stack).sType$Default()
                        .queryType(VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR).queryCount(BUILD_PARTS), null, handle), "ask for sizes");
                pools[i] = handle.get(0);
                freePools.add(i);
            }
        }
    }

    private PagedGeometryArena<RayBuffer> arena(LongPredicate fits) {
        return new PagedGeometryArena<>(PAGE_UNITS, Long.MAX_VALUE, units -> {
            if (!fits.test(units * UNIT)) return null;
            bytes += units * UNIT;
            return new RayBuffer(device, units * UNIT, false);
        }, page -> {
            bytes -= page.bytes;
            encoder.queueForDestroy(page);
        });
    }

    /** Whether neither a part to make smaller nor the structure over all parts is due. */
    boolean idle() { return !moved && (batches.isEmpty() || !batches.peek().finished); }
    /** Whether another {@link #build} can follow in this frame. */
    boolean canBuild() { return !freePools.isEmpty(); }
    /** For {@code accelerationStructureEXT} in a shader; 0 while there is nothing to search. */
    long address() { return topAddress; }
    /** The block at which a ray's coordinates start. */
    int originX() { return originX; }
    int originY() { return originY; }
    int originZ() { return originZ; }

    /**
     * Records the build of {@code wanted} from corners that are written by now, and makes earlier parts smaller.
     *
     * @return how many of them fit into this frame; the others have to be given again
     */
    int build(VkCommandBuffer commands, List<Part> wanted, List<List<Stretch>> stretches) {
        int count = 0;
        try (var stack = descriptions.push()) {
            var infos = VkAccelerationStructureBuildGeometryInfoKHR.calloc(Math.max(1, wanted.size()), stack);
            var ranges = stack.mallocPointer(Math.max(1, wanted.size()));
            var sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
            long used = 0;
            while (count < wanted.size()) {
                var part = wanted.get(count);
                var quads = stretches.get(count);
                var geometry = VkAccelerationStructureGeometryKHR.calloc(quads.size(), stack);
                var range = VkAccelerationStructureBuildRangeInfoKHR.calloc(quads.size(), stack);
                var triangles = stack.mallocInt(quads.size());
                for (int i = 0; i < quads.size(); i++) {
                    var stretch = quads.get(i);
                    var item = geometry.get(i).sType$Default().geometryType(VK_GEOMETRY_TYPE_TRIANGLES_KHR)
                            .flags(stretch.opaque() ? VK_GEOMETRY_OPAQUE_BIT_KHR : 0);
                    var data = item.geometry().triangles().sType$Default().vertexFormat(VK_FORMAT_R32G32B32_SFLOAT).vertexStride(CORNER_BYTES)
                            .maxVertex(Math.max(1, stretch.quads() * 4) - 1).indexType(VK_INDEX_TYPE_UINT32);
                    data.vertexData().deviceAddress(stretch.corners());
                    data.indexData().deviceAddress(indices.address);
                    range.get(i).primitiveCount(stretch.quads() * 2);
                    triangles.put(i, stretch.quads() * 2);
                }
                var info = infos.get(count).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR).flags(PART_FLAGS)
                        .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).pGeometries(geometry).geometryCount(quads.size());
                vkGetAccelerationStructureBuildSizesKHR(device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, info, triangles, sizes);
                long at = align(scratch.address + used, scratchAlignment) - scratch.address;
                if (at + sizes.buildScratchSize() > scratch.bytes) {
                    if (count == 0) throw new IllegalStateException("A part needs more room to be built than there is");
                    break;
                }
                used = at + sizes.buildScratchSize();
                place(part, fresh, sizes.accelerationStructureSize(), stack);
                info.dstAccelerationStructure(part.handle).scratchData().deviceAddress(scratch.address + at);
                ranges.put(count, range.address());
                for (var stretch : quads) builtQuads += stretch.quads();
                parts.add(part);
                count++;
            }
            shrink(commands, stack);
            if (count > 0) {
                VulkanCommandEncoder.memoryBarrier(commands, stack);
                vkCmdBuildAccelerationStructuresKHR(commands, infos.limit(count), ranges.limit(count));
                VulkanCommandEncoder.memoryBarrier(commands, stack);
                measure(commands, List.copyOf(wanted.subList(0, count)), stack);
                built += count;
                moved = true;
            }
        }
        return count;
    }

    private void measure(VkCommandBuffer commands, List<Part> done, MemoryStack stack) {
        var batch = new Batch(freePools.remove(), done);
        vkResetQueryPool(device, pools[batch.pool], 0, BUILD_PARTS);
        var handles = stack.mallocLong(done.size());
        for (var part : done) handles.put(part.handle);
        vkCmdWriteAccelerationStructuresPropertiesKHR(commands, handles.flip(), VK_QUERY_TYPE_ACCELERATION_STRUCTURE_COMPACTED_SIZE_KHR, pools[batch.pool], 0);
        batches.add(batch);
        encoder.queueForDestroy(() -> batch.finished = true);
    }

    /** Copies the parts of the oldest finished batch into places of their final size. */
    private void shrink(VkCommandBuffer commands, MemoryStack stack) {
        if (batches.isEmpty() || !batches.peek().finished) return;
        var batch = batches.remove();
        var sizes = stack.mallocLong(batch.parts.size());
        VulkanDiagnostics.check(vkGetQueryPoolResults(device, pools[batch.pool], 0, batch.parts.size(), sizes, Long.BYTES, VK_QUERY_RESULT_64_BIT), "read sizes");
        freePools.add(batch.pool);
        VulkanCommandEncoder.memoryBarrier(commands, stack);
        for (int i = 0; i < batch.parts.size(); i++) {
            var part = batch.parts.get(i);
            if (part.gone) continue;
            long before = part.handle;
            var slot = part.slot;
            var arena = part.arena;
            place(part, kept, sizes.get(i), stack);
            vkCmdCopyAccelerationStructureKHR(commands, VkCopyAccelerationStructureInfoKHR.calloc(stack).sType$Default().src(before).dst(part.handle)
                    .mode(VK_COPY_ACCELERATION_STRUCTURE_MODE_COMPACT_KHR));
            release(before, slot, arena);
            compacted++;
        }
        VulkanCommandEncoder.memoryBarrier(commands, stack);
        moved = true;
    }

    private void place(Part part, PagedGeometryArena<RayBuffer> arena, long size, MemoryStack stack) {
        part.arena = arena;
        part.slot = arena.allocate(Math.ceilDiv(size, UNIT)).orElseThrow(() -> new NoRoom());
        part.handle = create(part.slot.storage(), part.slot.first() * UNIT, size, VK_ACCELERATION_STRUCTURE_TYPE_BOTTOM_LEVEL_KHR, stack);
        part.address = address(part.handle, stack);
    }

    private long create(RayBuffer buffer, long offset, long size, int type, MemoryStack stack) {
        var result = stack.mallocLong(1);
        VulkanDiagnostics.check(vkCreateAccelerationStructureKHR(device, VkAccelerationStructureCreateInfoKHR.calloc(stack).sType$Default()
                .buffer(buffer.handle).offset(offset).size(size).type(type), null, result), "create a structure for rays");
        objects++;
        return result.get(0);
    }

    private long address(long handle, MemoryStack stack) {
        return vkGetAccelerationStructureDeviceAddressKHR(device, VkAccelerationStructureDeviceAddressInfoKHR.calloc(stack).sType$Default().accelerationStructure(handle));
    }

    /** Once no submitted frame uses it. */
    private void release(long handle, PagedGeometryArena.Slot<RayBuffer> slot, PagedGeometryArena<RayBuffer> arena) {
        encoder.queueForDestroy(() -> {
            vkDestroyAccelerationStructureKHR(device, handle, null);
            objects--;
            // Not inside the game's own list of what to destroy: this may give up a page.
            if (!closed) reusable.add(() -> arena.free(slot));
        });
    }

    void remove(Part part) {
        if (part.gone) return;
        part.gone = true;
        if (!part.built()) return;
        release(part.handle, part.slot, part.arena);
        moved = true;
    }

    /** Frees what the GPU has finished with. Before anything else in a frame. */
    void begin() {
        reusable.forEach(Runnable::run);
        reusable.clear();
    }

    /**
     * Builds the structure over all parts again if one came, moved or went. Rays start near the given block: coordinates stay
     * small, and whole blocks keep the corners exact.
     */
    void place(VkCommandBuffer commands, int x, int y, int z) {
        if (!moved) return;
        moved = false;
        parts.removeIf(part -> part.gone);
        originX = x;
        originY = y;
        originZ = z;
        try (var stack = MemoryStack.stackPush()) {
            if (parts.size() > topCapacity) grow(stack);
            long at = (long) instanceSlot * topCapacity * INSTANCE_BYTES;
            instanceSlot = (instanceSlot + 1) % SLOTS;
            var data = instances.data(at, (long) parts.size() * INSTANCE_BYTES);
            for (var part : parts) {
                data.putFloat(1).putFloat(0).putFloat(0).putFloat(part.x - x);
                data.putFloat(0).putFloat(1).putFloat(0).putFloat(part.y - y);
                data.putFloat(0).putFloat(0).putFloat(1).putFloat(part.z - z);
                // Mask for every ray; both sides of a face count, as they do for the shadow map.
                data.putInt(255 << 24).putInt(VK_GEOMETRY_INSTANCE_TRIANGLE_FACING_CULL_DISABLE_BIT_KHR << 24).putLong(part.address);
            }
            var info = top(stack, instances.address + at);
            info.get(0).dstAccelerationStructure(topHandle).scratchData().deviceAddress(align(scratch.address, scratchAlignment));
            var range = VkAccelerationStructureBuildRangeInfoKHR.calloc(1, stack);
            range.get(0).primitiveCount(parts.size());
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            vkCmdBuildAccelerationStructuresKHR(commands, info, stack.pointers(range.address()));
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            tops++;
        }
    }

    private static VkAccelerationStructureBuildGeometryInfoKHR.Buffer top(MemoryStack stack, long instances) {
        var geometry = VkAccelerationStructureGeometryKHR.calloc(1, stack);
        geometry.get(0).sType$Default().geometryType(VK_GEOMETRY_TYPE_INSTANCES_KHR);
        geometry.get(0).geometry().instances().sType$Default().data().deviceAddress(instances);
        var info = VkAccelerationStructureBuildGeometryInfoKHR.calloc(1, stack);
        info.get(0).sType$Default().type(VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR).flags(VK_BUILD_ACCELERATION_STRUCTURE_PREFER_FAST_TRACE_BIT_KHR)
                .mode(VK_BUILD_ACCELERATION_STRUCTURE_MODE_BUILD_KHR).pGeometries(geometry).geometryCount(1);
        return info;
    }

    private void grow(MemoryStack stack) {
        releaseTop();
        topCapacity = Math.max(4096, Long.highestOneBit(parts.size()) << 1);
        instances = new RayBuffer(device, SLOTS * topCapacity * INSTANCE_BYTES, true);
        instanceSlot = 0;
        var sizes = VkAccelerationStructureBuildSizesInfoKHR.calloc(stack).sType$Default();
        vkGetAccelerationStructureBuildSizesKHR(device, VK_ACCELERATION_STRUCTURE_BUILD_TYPE_DEVICE_KHR, top(stack, 0).get(0),
                stack.ints(Math.toIntExact(topCapacity)), sizes);
        if (sizes.buildScratchSize() + scratchAlignment > scratch.bytes) throw new IllegalStateException("Too many parts for one structure");
        top = new RayBuffer(device, sizes.accelerationStructureSize(), false);
        topHandle = create(top, 0, sizes.accelerationStructureSize(), VK_ACCELERATION_STRUCTURE_TYPE_TOP_LEVEL_KHR, stack);
        topAddress = address(topHandle, stack);
    }

    private void releaseTop() {
        if (top == null) return;
        long handle = topHandle;
        encoder.queueForDestroy(() -> {
            vkDestroyAccelerationStructureKHR(device, handle, null);
            objects--;
        });
        encoder.queueForDestroy(top);
        encoder.queueForDestroy(instances);
        top = instances = null;
        topHandle = topAddress = topCapacity = 0;
    }

    private static long align(long value, long alignment) { return value + alignment - 1 & -alignment; }

    /** What the structures and what is needed to build them take. */
    long bytes() { return bytes + indices.bytes + scratch.bytes + (top == null ? 0 : top.bytes); }

    Map<String, Object> statistics() {
        var result = new LinkedHashMap<String, Object>();
        result.put("parts", parts.size());
        result.put("partsBuilt", built);
        result.put("quadsBuilt", builtQuads);
        result.put("partsCompacted", compacted);
        result.put("topBuilt", tops);
        result.put("structures", objects);
        result.put("freshBytes", fresh.usage().live() * UNIT);
        result.put("keptBytes", kept.usage().live() * UNIT);
        result.put("bytes", bytes());
        return result;
    }

    /** Everything goes once the GPU is done with it. */
    @Override public void close() {
        if (closed) return;
        parts.forEach(this::remove);
        parts.clear();
        closed = true;
        releaseTop();
        fresh.close();
        kept.close();
        for (var buffer : List.of(indices, scratch)) encoder.queueForDestroy(buffer);
        encoder.queueForDestroy(() -> { for (long pool : pools) vkDestroyQueryPool(device, pool, null); });
    }

    /** Structures that still exist; 0 once a closed store is fully gone. */
    long objects() { return objects; }
}
