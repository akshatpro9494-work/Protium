package dev.unifiedrenderer.integration.plain;

import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.attribute.EnvironmentAttributeLayer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/**
 * Each tick the game looks at 1334 random blocks around the player: whether they do something, whether they hold a fluid and which
 * particles float in their biome. Nearly all are air or stone in a biome without particles. A section lists its biomes, so one look at
 * the sections within reach answers the last question for all of them, and only a block that has something to do is left to the
 * game. What it does stays the game's; only the frames that run a tick get shorter.
 */
public final class AmbientParticles {
    /** How often and how far the game looks, each time once near and once far. */
    private static final int TIMES = 667, NEAR = 16, REACH = 32;
    /** Sections that this reach can touch along one axis. */
    private static final int SIDE = 5;
    private static final Predicate<Holder<Biome>> HAS = biome -> biome.value().getAttributes().contains(EnvironmentAttributes.AMBIENT_PARTICLES);
    /** Whether blocks of this class do anything when the game looks at them. */
    private static final ClassValue<Boolean> ANIMATED = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            for (var at = type; at != Block.class; at = at.getSuperclass()) try {
                at.getDeclaredMethod("animateTick", BlockState.class, Level.class, BlockPos.class, RandomSource.class);
                return true;
            } catch (NoSuchMethodException inherited) { /* its parent may */ }
            return false;
        }
    };
    /** Within reach, without those that hold only air. Filled for the length of one call. */
    private static final LevelChunkSection[] sections = new LevelChunkSection[SIDE * SIDE * SIDE];
    private static final BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();

    /** The layers that decide about an attribute. */
    public interface Layers { List<? extends EnvironmentAttributeLayer<?>> unifiedRenderer$ambientParticleLayers(); }

    public interface Sampler { List<? extends EnvironmentAttributeLayer<?>> unifiedRenderer$layers(); }

    private AmbientParticles() {}

    /** Whether no block the game may look at around this one has any. False when that is not certain. Notes the sections for {@link #look}. */
    public static boolean noneAround(ClientLevel level, int x, int y, int z) {
        var attributes = level.environmentAttributes();
        var layers = ((Layers) (Object) attributes).unifiedRenderer$ambientParticleLayers();
        // The one layer of the biomes, over a dimension that has none itself. Anything else is left to the game.
        if (layers == null || layers.size() > 1 || layers.size() == 1 && !(layers.getFirst() instanceof EnvironmentAttributeLayer.Positional)
                || !attributes.getDimensionValue(EnvironmentAttributes.AMBIENT_PARTICLES).isEmpty()) return false;
        int firstX = first(x), firstY = first(y), firstZ = first(z), count = level.getSectionsCount();
        for (int chunkX = 0; chunkX < SIDE; chunkX++) for (int chunkZ = 0; chunkZ < SIDE; chunkZ++) {
            var chunk = level.getChunk(firstX + chunkX, firstZ + chunkZ, ChunkStatus.BIOMES, false);
            if (chunk == null || chunk instanceof EmptyLevelChunk) return false;
            for (int sectionY = 0; sectionY < SIDE; sectionY++) {
                int index = level.getSectionIndexFromSectionY(firstY + sectionY);
                // Above and below the world the biomes of its last sections go on, but there are no blocks.
                var section = chunk.getSection(Math.clamp(index, 0, count - 1));
                if (!layers.isEmpty() && section.getBiomes().maybeHas(HAS)) return false;
                sections[(chunkX * SIDE + chunkZ) * SIDE + sectionY] = index < 0 || index >= count || section.hasOnlyAir() ? null : section;
            }
        }
        return true;
    }

    /** The game's own look around, after {@link #noneAround} was true, for a player that holds no block with a marker. */
    public static void look(ClientLevel level, int x, int y, int z) {
        var random = RandomSource.createThreadLocalInstance();
        for (int i = 0; i < TIMES; i++) {
            look(level, x, y, z, NEAR, random);
            look(level, x, y, z, REACH, random);
        }
    }

    private static void look(ClientLevel level, int x, int y, int z, int reach, RandomSource random) {
        // Six numbers below the reach, which is a power of two: near the middle more often than far from it, as in the game.
        int bits = random.nextInt(), mask = reach - 1;
        int blockX = x + (bits & mask) - (bits >>> 5 & mask), blockY = y + (bits >>> 10 & mask) - (bits >>> 15 & mask), blockZ = z + (bits >>> 20 & mask) - (bits >>> 25 & mask);
        var section = sections[(((blockX >> 4) - first(x)) * SIDE + (blockZ >> 4) - first(z)) * SIDE + (blockY >> 4) - first(y)];
        if (section == null) return;
        var state = section.getBlockState(blockX & 15, blockY & 15, blockZ & 15);
        // With a reach of one the game looks at exactly this block.
        if (ANIMATED.get(state.getBlock().getClass()) || !state.getFluidState().isEmpty()) level.doAnimateTick(blockX, blockY, blockZ, 1, random, null, at);
    }

    /** Holds nothing of a world between two ticks. */
    public static void done() { Arrays.fill(sections, null); }

    private static int first(int block) { return SectionPos.blockToSectionCoord(block - REACH + 1); }
}
