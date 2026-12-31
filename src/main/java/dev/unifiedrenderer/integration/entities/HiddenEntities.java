package dev.unifiedrenderer.integration.entities;

import dev.unifiedrenderer.game.WorldState;
import dev.unifiedrenderer.integration.RenderMode;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher;
import net.minecraft.client.renderer.entity.EntityRenderer;
import net.minecraft.client.renderer.state.level.LevelRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.phys.AABB;

import java.util.BitSet;

/**
 * Leaves out creatures, items, chests and the like that solid blocks hide from the camera. The game does so by whole sections only
 * and draws everybody in the house one walks past. The blocks are those the drawn mesh of each section was made from, so a wall
 * that is not on the screen yet hides nothing. Only what the camera sees is decided here; shadows have their own list.
 */
public final class HiddenEntities {
    private static final boolean ENABLED = RenderMode.CURRENT == RenderMode.PLAY && dev.unifiedrenderer.settings.Setting.HIDDEN_ENTITIES.on();
    /** The walk animation moves the view by up to a tenth of a block. */
    private static final double BOB = .11;
    /** The game's near plane, and room for the field of view to grow within a frame. */
    private static final double NEAR_PLANE = .05 * 1.2, LEAST_NEAR = .16;
    /** Sections remembered for the length of a frame, by a part of their position. */
    private static final int REMEMBERED = 1024;

    /** A mesh that knows its solid blocks: 4096 bits by x, z and y, or null when there are none. */
    public interface Solid {
        long[] unifiedRenderer$solid();
        default void unifiedRenderer$solid(long[] blocks) { throw new UnsupportedOperationException(); }
    }

    /** What the game keeps to its renderers. */
    public interface Renderer {
        AABB unifiedRenderer$box(Entity entity, float partial);
        boolean unifiedRenderer$showsName(Entity entity, double distance);
    }

    /** Renderers with a rule of their own for what is visible draw more than the box of their entity, such as beams and lines. */
    private static final ClassValue<Boolean> OWN_RULE = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            for (var at = type; at != EntityRenderer.class && at != null; at = at.getSuperclass())
                for (var method : at.getDeclaredMethods()) if (method.getName().equals("shouldRender") || method.getName().equals("affectedByCulling")) return true;
            return false;
        }
    };

    private static final long[] keys = new long[REMEMBERED];
    private static final long[][] solids = new long[REMEMBERED][];
    private static final int[] stamps = new int[REMEMBERED];
    private static int stamp;
    private static ViewArea area;
    private static final HiddenBox test = new HiddenBox(HiddenEntities::solid);
    private static boolean use = ENABLED, looking;
    private static double eyeX, eyeY, eyeZ;
    private static long tested, hidden;

    private HiddenEntities() {}

    /** For tests that compare. */
    public static void use(boolean hide) { use = ENABLED && hide; }

    /** The world is closed. */
    public static void left() { area = null; }

    /** On a thread that builds sections. */
    public static long[] solid(BitSet blocks) { return ENABLED && !blocks.isEmpty() ? java.util.Arrays.copyOf(blocks.toLongArray(), 64) : null; }

    /** Before the entities or block entities of a frame are collected. */
    public static void look(ViewArea sections, LevelRenderState state, double x, double y, double z) {
        looking = use && sections != null && !WorldState.wireframe(state) && Minecraft.getInstance().smartCull;
        if (!looking) return;
        area = sections;
        stamp++;
        eyeX = x;
        eyeY = y;
        eyeZ = z;
        var projection = state.cameraRenderState.projectionMatrix;
        // The corner of the near plane, by the picture's half width and height at a distance of one.
        double width = 1 / projection.m00(), height = 1 / projection.m11(), near = NEAR_PLANE * Math.sqrt(1 + width * width + height * height);
        if (!Double.isFinite(near)) {
            looking = false;
            return;
        }
        test.look(x, y, z, BOB, Math.max(LEAST_NEAR, near));
    }

    /** Whether nothing of this entity can be seen. */
    public static boolean hidden(Entity entity, float partial) {
        if (!looking) return false;
        var mc = Minecraft.getInstance();
        var dispatcher = mc.getEntityRenderDispatcher();
        var renderer = dispatcher.getRenderer(entity);
        // What shows through walls or reaches farther than its box.
        if (OWN_RULE.get(renderer.getClass()) || entity.displayFireAnimation() || mc.shouldEntityAppearGlowing(entity) || entity.hasIndirectPassenger(mc.player) || entity == mc.getCameraEntity()
                || entity instanceof Leashable leashed && leashed.getLeashHolder() != null) return false;
        var own = (Renderer) renderer;
        var box = own.unifiedRenderer$box(entity, partial);
        if (box.hasNaN() || box.getSize() == 0) return false;
        // As much room as the game leaves around it, and down to the ground for the shadow under a creature in the air.
        double down = entity.onGround() ? .5 : 2;
        return count(test.hidden(box.minX - .5, box.minY - down, box.minZ - .5, box.maxX + .5, box.maxY + .5, box.maxZ + .5))
                && !own.unifiedRenderer$showsName(entity, entity.distanceToSqr(eyeX, eyeY, eyeZ));
    }

    /** Whether nothing of this block entity can be seen. Those of other mods may be of any size. */
    public static boolean hidden(BlockEntity block, BlockEntityRenderDispatcher dispatcher) {
        if (!looking || block instanceof PistonMovingBlockEntity) return false;
        var renderer = dispatcher.getRenderer(block);
        if (renderer == null || renderer.shouldRenderOffScreen() || !BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(block.getType()).getNamespace().equals("minecraft")) return false;
        BlockPos at = block.getBlockPos();
        // A banner is two blocks high, and an open lid or a large skull comes out of its block.
        return count(test.hidden(at.getX() - .5, at.getY() - .5, at.getZ() - .5, at.getX() + 1.5, at.getY() + 2, at.getZ() + 1.5));
    }

    private static boolean count(boolean result) {
        tested++;
        if (result) hidden++;
        return result;
    }

    /** Whether a drawn section has a solid block there. */
    private static boolean solid(int x, int y, int z) {
        int sectionX = x >> 4, sectionY = y >> 4, sectionZ = z >> 4, at = (sectionX & 15) << 6 | (sectionZ & 7) << 3 | sectionY & 7;
        long key = SectionPos.asLong(sectionX, sectionY, sectionZ);
        if (stamps[at] != stamp || keys[at] != key) {
            stamps[at] = stamp;
            keys[at] = key;
            var section = area.getRenderSectionAt(new BlockPos(x, y, z));
            solids[at] = section != null && section.getSectionNode() == key ? ((Solid) section).unifiedRenderer$solid() : null;
        }
        var blocks = solids[at];
        return blocks != null && (blocks[(y & 15) << 2 | (z & 15) >> 2] >>> ((z & 3) << 4 | x & 15) & 1) != 0;
    }

    public static String statistics() { return hidden + " of " + tested + " entities and block entities in view left out behind blocks"; }
}
