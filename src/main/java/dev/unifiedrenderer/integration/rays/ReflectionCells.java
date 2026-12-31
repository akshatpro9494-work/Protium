package dev.unifiedrenderer.integration.rays;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import org.lwjgl.vulkan.VkDevice;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongPredicate;

import static org.lwjgl.vulkan.VK10.*;

/**
 * The blocks around the camera as whole cells, in which the ray tracing cores find what a reflection meets. The shader pack
 * looks for that block by block; see {@link dev.unifiedrenderer.shader.runtime.TracedReflections}.
 *
 * <p>Terrain needs the card's memory more: when it gets full, the structures go and the pack searches itself until there is room.
 */
public final class ReflectionCells implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    private static final int FACES = 1 << 14, SLOTS = 4, FAR = 1 << 28;
    /** What must be free to begin, and to stay. */
    private static final long ROOM = 256L << 20, SPARE = 32L << 20;
    /** What a frame builds of the sections that no ray can reach yet. Little, as they come together with new terrain. */
    private static final int AHEAD_FACES = 2048, AHEAD_PARTS = 4;
    private static final long LOOK_NANOS = 2_000_000_000L;

    public static final class Section {
        private final int x, y, z;
        private final int[] faces;
        /** Null while the section is out of reach. */
        private RayStructures.Part part;
        private boolean gone;

        private Section(int x, int y, int z, int[] faces) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.faces = faces;
        }
    }

    private final VkDevice device;
    private final VulkanCommandEncoder encoder;
    private final LongPredicate fits;
    /** Null while the card has no room for it. */
    private RayStructures structures;
    /** The corners of a frame's faces, one share for each frame that the GPU may still read. */
    private RayBuffer corners;
    /** All sections that have blocks, by their place, and those that have a part. */
    private final Long2ObjectOpenHashMap<Section> sections = new Long2ObjectOpenHashMap<>();
    private final ArrayList<Section> held = new ArrayList<>();
    /** Sections to build: those that a ray can reach now, and those that it can once the camera has moved on. */
    private final ArrayDeque<Section> waiting = new ArrayDeque<>(), ahead = new ArrayDeque<>();
    private int reach, reachUp;
    /** The camera's section, in blocks. */
    private int x = FAR, y, z;
    private int slot;
    private long lookAt = System.nanoTime();
    private boolean told, broken, closed;

    /** @param fits whether the card has room for so many bytes */
    public ReflectionCells(VkDevice device, VulkanCommandEncoder encoder, LongPredicate fits) {
        this.device = device;
        this.encoder = encoder;
        this.fits = fits;
    }

    /** How far the pack's grid goes from the camera, and up and down. Another pack may have another grid. */
    public void reach(int sideways, int up) {
        if (sideways == reach && up == reachUp) return;
        reach = sideways;
        reachUp = up;
        // The next frame looks at all sections again.
        x = FAR;
    }

    /** @param faces of {@link BlockCells} */
    public Section add(int blockX, int blockY, int blockZ, int[] faces) {
        var section = new Section(blockX, blockY, blockZ, faces);
        if (faces.length == 0) return section;
        sections.put(SectionPos.asLong(blockX >> 4, blockY >> 4, blockZ >> 4), section);
        if (near(section, 16)) enter(section);
        return section;
    }

    public void remove(Section section) {
        section.gone = true;
        sections.remove(SectionPos.asLong(section.x >> 4, section.y >> 4, section.z >> 4), section);
        if (section.part != null) structures.remove(section.part);
    }

    private void enter(Section section) {
        section.part = new RayStructures.Part(section.x, section.y, section.z);
        held.add(section);
        (near(section, 0) ? waiting : ahead).add(section);
    }

    /** Whether a part of the grid may lie in the section wherever the camera is in its own; its blocks can reach one further down. */
    private boolean near(Section section, int margin) { return near(section.x, section.y, section.z, margin); }
    private boolean near(int atX, int atY, int atZ, int margin) {
        return Math.abs(atX - x) <= reach + 16 + margin && Math.abs(atZ - z) <= reach + 16 + margin && Math.abs(atY - y) <= reachUp + 16 + margin;
    }

    /**
     * Sections come one step before a ray can reach them, so that they can be built bit by bit, and go two steps after, so that
     * a border that is crossed again and again costs nothing.
     */
    private void move(int x, int y, int z) {
        if (x == this.x && y == this.y && z == this.z) return;
        this.x = x;
        this.y = y;
        this.z = z;
        held.removeIf(section -> {
            if (section.part == null || near(section, 32)) return section.gone;
            structures.remove(section.part);
            section.part = null;
            return true;
        });
        int side = reach + 32 & -16, up = reachUp + 32 & -16;
        for (int atY = y - up; atY <= y + up; atY += 16) for (int atX = x - side; atX <= x + side; atX += 16) for (int atZ = z - side; atZ <= z + side; atZ += 16) {
            var section = sections.get(SectionPos.asLong(atX >> 4, atY >> 4, atZ >> 4));
            if (section != null && section.part == null) enter(section);
        }
        for (int count = ahead.size(); count > 0; count--) {
            var section = ahead.remove();
            (near(section, 0) ? waiting : ahead).add(section);
        }
    }

    /** Records the work of this frame, if there is room for it. */
    public void record(int cameraX, int cameraY, int cameraZ) {
        RenderSystem.assertOnRenderThread();
        if (broken) return;
        long now = System.nanoTime();
        try {
            if (now - lookAt >= 0) {
                lookAt = now + LOOK_NANOS;
                boolean room = fits.test(structures == null ? ROOM : SPARE);
                if (room && structures == null) begin();
                else if (!room) end();
            }
            if (structures != null) work(cameraX, cameraY, cameraZ);
        } catch (RayStructures.NoRoom full) {
            end();
        } catch (RuntimeException failure) {
            LOGGER.warn("Reflections are not traced any more; the shader pack searches itself", failure);
            broken = true;
            end();
        }
    }

    private void begin() {
        structures = new RayStructures(device, encoder, FACES, fits);
        corners = new RayBuffer(device, (long) SLOTS * FACES * RayStructures.QUAD_BYTES, true);
        // The next look at all sections finds those in reach.
        x = FAR;
        if (told) LOGGER.info("Reflections are traced again");
        told = false;
    }

    private void end() {
        if (!told && !broken) LOGGER.info("Reflections are not traced while the graphics card has no room for it");
        told = true;
        release();
        lookAt = System.nanoTime() + LOOK_NANOS;
    }

    private void release() {
        x = FAR;
        waiting.clear();
        ahead.clear();
        for (var section : held) section.part = null;
        held.clear();
        if (structures != null) structures.close();
        if (corners != null) encoder.queueForDestroy(corners);
        structures = null;
        corners = null;
    }

    private void work(int cameraX, int cameraY, int cameraZ) {
        structures.begin();
        move(cameraX & -16, cameraY & -16, cameraZ & -16);
        if (waiting.isEmpty() && ahead.isEmpty() && structures.idle()) return;
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        var parts = new ArrayList<RayStructures.Part>();
        var stretches = new ArrayList<List<RayStructures.Stretch>>();
        if (!(waiting.isEmpty() && ahead.isEmpty()) && structures.canBuild()) collect(parts, stretches);
        int done = structures.build(commands, parts, stretches);
        if (done != parts.size()) throw new IllegalStateException("The blocks of a frame did not fit");
        structures.place(commands, x, y, z);
        if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not record the blocks for reflections");
        encoder.execute(commands);
    }

    private void collect(List<RayStructures.Part> parts, List<List<RayStructures.Stretch>> stretches) {
        slot = (slot + 1) % SLOTS;
        long at = (long) slot * FACES * RayStructures.QUAD_BYTES;
        var data = corners.data(at, (long) FACES * RayStructures.QUAD_BYTES).asFloatBuffer();
        int used = 0;
        while (parts.size() < RayStructures.BUILD_PARTS) {
            var queue = waiting.isEmpty() && used < AHEAD_FACES && parts.size() < AHEAD_PARTS ? ahead : waiting;
            var section = queue.peek();
            if (section == null) return;
            if (!section.gone && section.part != null && !section.part.built()) {
                var faces = section.faces;
                if (faces.length > FACES) throw new IllegalStateException("A section has " + faces.length + " faces");
                if (used + faces.length > FACES) return;
                var own = new ArrayList<RayStructures.Stretch>(BlockCells.GROUPS);
                int from = 0;
                for (int group = 0; group < BlockCells.GROUPS; group++) {
                    int to = from;
                    while (to < faces.length && BlockCells.group(faces[to]) == group) {
                        for (int corner = 0; corner < 4; corner++) for (int axis = 0; axis < 3; axis++) data.put(BlockCells.coordinate(faces[to], corner, axis));
                        to++;
                    }
                    // Every group, so that the number of a geometry tells the axis.
                    own.add(new RayStructures.Stretch(corners.address + at + (long) (used + from) * RayStructures.QUAD_BYTES, to - from, group < 6));
                    from = to;
                }
                used += faces.length;
                parts.add(section.part);
                stretches.add(own);
            }
            queue.remove();
        }
    }

    /** For the shader, or 0 while a block may be missing. */
    public long address() { return structures != null && waiting.isEmpty() ? structures.address() : 0; }
    /** What to add to a place counted from the camera's block. */
    public int[] offset(int cameraX, int cameraY, int cameraZ) {
        if (structures == null) return new int[3];
        return new int[]{cameraX - structures.originX(), cameraY - structures.originY(), cameraZ - structures.originZ()};
    }

    public Map<String, Object> statistics() {
        if (structures == null) return Map.of("traced", false);
        var result = structures.statistics();
        result.put("waiting", waiting.size());
        result.put("ahead", ahead.size());
        return result;
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        release();
        sections.clear();
    }
}
