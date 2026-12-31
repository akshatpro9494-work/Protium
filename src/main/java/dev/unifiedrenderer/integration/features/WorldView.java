package dev.unifiedrenderer.integration.features;

import dev.unifiedrenderer.game.WorldState;
import dev.unifiedrenderer.settings.Setting;
import net.minecraft.client.Camera;
import net.minecraft.client.renderer.fog.FogData;
import net.minecraft.core.particles.ParticleType;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.material.FogType;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListSet;

/** What of the world the player does not want to see. */
public final class WorldView {
    /** An animated texture that knows which one it is. */
    public interface Moving { void unifiedRenderer$name(String name); }

    public static final Features.Names HIDDEN_PARTICLES = new Features.Names(Setting.HIDDEN_PARTICLES), STILL_TEXTURES = new Features.Names(Setting.STILL_TEXTURES);
    private static final float FAR = 1e7f;
    private static final Map<ParticleType<?>, String> names = new IdentityHashMap<>();
    private static final Set<String> moving = new ConcurrentSkipListSet<>();

    private WorldView() {}

    public static boolean hides(ParticleType<?> kind) { return HIDDEN_PARTICLES.contains(name(kind)); }

    public static boolean hidesPieces() { return hides(ParticleTypes.BLOCK); }

    private static String name(ParticleType<?> kind) {
        return names.computeIfAbsent(kind, type -> String.valueOf(BuiltInRegistries.PARTICLE_TYPE.getKey(type)));
    }

    public static List<String> particles() { return BuiltInRegistries.PARTICLE_TYPE.keySet().stream().map(Object::toString).sorted().toList(); }

    /** While textures are loaded, on several threads. */
    public static void moves(String texture) { moving.add(texture); }

    public static List<String> movingTextures() { return List.copyOf(moving); }

    public static boolean still(String texture) { return STILL_TEXTURES.contains(texture); }

    /** Fog that tells something about the player stays: under water, in lava and snow, and from blindness and darkness. */
    public static void clear(FogData fog, Camera camera) {
        if (WorldState.around(camera) != FogType.NONE) return;
        if (camera.entity() instanceof LivingEntity living && (living.hasEffect(MobEffects.BLINDNESS) || living.hasEffect(MobEffects.DARKNESS))) return;
        if (!Setting.WORLD_FOG.on()) fog.environmentalStart = fog.environmentalEnd = FAR;
        if (!Setting.DISTANCE_FOG.on()) fog.renderDistanceStart = fog.renderDistanceEnd = FAR;
    }
}
