package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.game.WorldState;
import net.minecraft.client.Camera;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.MaceItem;
import net.minecraft.world.level.gamerules.GameRules;

import java.util.Map;

/**
 * What the companion mod of Euphoria Patches tells its pack, worked out here so that the pack looks the same without it.
 * {@link dev.unifiedrenderer.shader.runtime.ShaderEnvironment} announces the values to the pack.
 */
public final class CompanionValues {
    /** A stall counts as at most this long. */
    private static final double LONGEST_STEP = 0.25;
    private static final double SECOND = 1e9;
    private static long lastNanos;
    private static double frozenSeconds;

    /** The ring that runs over the ground after a smash with the mace. */
    private static final class Wave {
        private int x, y, z;
        /** 0 for a wave that is over. */
        private long start;
        private double seconds;
        private float strength;

        void start(BlockPos place, float strength, long now) {
            x = place.getX(); y = place.getY(); z = place.getZ();
            this.strength = strength;
            seconds = 0.85 - 0.35 * strength;
            start = now;
        }

        /** From 0 to 1, or -1 for a wave that is over. */
        float progress(long now) {
            if (start == 0) return -1;
            double progress = (now - start) / SECOND / seconds;
            if (progress < 1) return (float) progress;
            start = 0;
            return -1;
        }

        UniformBlockWriter.Value place() { return UniformBlockWriter.ints(x, y, z); }
    }

    private static final Wave FIRST = new Wave(), SECOND_WAVE = new Wave();
    /** The game does not say how hard another player struck. */
    private static final float UNKNOWN_STRENGTH = 0.5f;
    private static final long OWN_SMASH = 1_500_000_000L;
    private static float ownStrength;
    private static long ownNanos;

    private CompanionValues() {}

    static void add(Map<String, UniformBlockWriter.Value> values, Minecraft game, Camera camera, float partial, boolean ownBiome) {
        long now = System.nanoTime();
        // The integrated server's rule. The client of another server is not told, so there the time counts as running.
        var server = game.getSingleplayerServer();
        boolean advancing = server == null || server.getGameRules().get(GameRules.ADVANCE_TIME);
        if (lastNanos != 0 && !advancing && TestTools.pinned() == null) frozenSeconds += Math.min((now - lastNanos) / SECOND, LONGEST_STEP);
        lastNanos = now;
        values.put("euphoriaPatchesIsDayAdvancing", UniformBlockWriter.bools(advancing));
        values.put("euphoriaPatchesFrozenTimeOffset", UniformBlockWriter.floats((float) frozenSeconds));
        // The time of day of the real world, which the pack's black hole turns by.
        values.put("euphoriaPatchesCurrentDayMillis", UniformBlockWriter.ints(dayMillis()));
        values.put("euphoriaPatchesIsCurrentBiomeModded", UniformBlockWriter.bools(!ownBiome));
        values.put("euphoriaPatchesCloudAlpha", UniformBlockWriter.floats(WorldState.cloudAlpha(camera.attributeProbe(), partial)));
        float first = FIRST.progress(now), second = SECOND_WAVE.progress(now);
        values.put("euphoriaPatchesMaceWavePos0", FIRST.place());
        values.put("euphoriaPatchesMaceWavePos1", SECOND_WAVE.place());
        values.put("euphoriaPatchesMaceWaveState", UniformBlockWriter.floats(first, first < 0 ? 0 : FIRST.strength, second, second < 0 ? 0 : SECOND_WAVE.strength));
    }

    /** Hook: the local player strikes. The smash itself is only known once the server confirms it. */
    public static void attack(Player player) {
        if (!(player.getMainHandItem().getItem() instanceof MaceItem) || !MaceItem.canSmashAttack(player)) return;
        ownStrength = (float) ((Math.min(player.fallDistance, 10) - 1.5) / 8.5);
        ownNanos = System.nanoTime();
    }

    /** Hook: the game shows a smash. */
    public static void smash(BlockPos place) {
        long now = System.nanoTime();
        float strength = ownNanos != 0 && now - ownNanos <= OWN_SMASH ? ownStrength : UNKNOWN_STRENGTH;
        ownNanos = 0;
        (FIRST.start <= SECOND_WAVE.start ? FIRST : SECOND_WAVE).start(place, strength, now);
    }

    /** The time of day of the real world: the black hole of Euphoria Patches wanders by it. */
    private static int dayMillis() {
        var pinned = TestTools.pinned();
        return pinned != null ? pinned.dayMillis() : (int) (System.currentTimeMillis() % 86_400_000L);
    }
}
