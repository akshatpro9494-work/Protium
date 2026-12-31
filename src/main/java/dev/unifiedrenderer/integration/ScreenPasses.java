package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Everything of the native renderer whose size is the window's: the pack's color and depth images with their history,
 * and the passes that draw into them. A resize replaces this set and leaves shadow maps, light volumes and terrain alone.
 */
final class ScreenPasses implements AutoCloseable {
    final int width, height;
    final OverworldFrameSchedule.Frame schedule;
    final NativeOverworldTargets targets;
    final NativePackInputs inputs;
    final NativePackTerrain terrain;
    final Map<String, NativeOverworldFullscreen> fullscreen = new LinkedHashMap<>();
    final Map<NativePackParticles.Route, NativePackParticles> particles = new EnumMap<>(NativePackParticles.Route.class);
    NativePackSky sky;
    NativePackWeather weather;
    NativePackClouds clouds;
    NativeOpaqueBlocks models;
    NativePackHand hand;
    /** How many stages of the schedule have their passes. */
    int prepared;
    private boolean closed;

    ScreenPasses(NativeOverworldTargets.Configuration configuration, int width, int height, NativePackResources fixed,
                 NativeGraphicsBindings.Limits limits, FrameObserver observer) {
        this.width = width;
        this.height = height;
        var planned = configuration.schedule();
        var image = planned.images().stream().filter(spec -> spec.id().equals("packFinal")).findFirst().orElseThrow();
        schedule = image.width() == width && image.height() == height ? planned : configuration.sizing().at(width, height);
        targets = new NativeOverworldTargets(schedule, width, height, observer);
        inputs = new NativePackInputs(targets, fixed, configuration.readsCenterDepth()
                ? SceneInputSession.current().orElseThrow().centerDepthHalfLife() : null);
        terrain = new NativePackTerrain(targets, inputs, configuration.terrain(), configuration.cutout(), configuration.water(), limits);
    }

    boolean fits(int width, int height) { return this.width == width && this.height == height; }

    /** Whether no pass would wait for the driver on its first draw. */
    boolean ready() {
        return prepared == schedule.stages().size() && terrain.ready() && fullscreen.values().stream().allMatch(NativeOverworldFullscreen::ready)
                && (sky == null || sky.ready()) && (weather == null || weather.ready()) && (clouds == null || clouds.ready())
                && particles.values().stream().allMatch(NativePackParticles::ready) && (models == null || models.features().ready());
    }

    /** The game destroys the objects after its last submission that uses them. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        var owned = new ArrayList<AutoCloseable>(List.copyOf(fullscreen.values()).reversed());
        if (sky != null) owned.add(sky::close);
        if (weather != null) owned.add(weather::close);
        if (clouds != null) owned.add(clouds::close);
        particles.values().forEach(batch -> owned.add(batch::close));
        if (models != null) owned.add(models::close);
        if (hand != null) owned.add(hand::close);
        owned.add(terrain);
        owned.add(inputs);
        owned.add(targets);
        closeAll(owned, "Could not retire the window-sized passes");
    }

    boolean retired() {
        return closed && targets.retired() && inputs.retired() && terrain.destroyed()
                && fullscreen.values().stream().allMatch(NativeOverworldFullscreen::destroyed)
                && (sky == null || sky.retired()) && (weather == null || weather.retired()) && (clouds == null || clouds.retired())
                && particles.values().stream().allMatch(NativePackParticles::retired)
                && (models == null || models.retired()) && (hand == null || hand.retired());
    }

    /** Closes every resource even when one fails, then reports all failures together. */
    static void closeAll(List<? extends AutoCloseable> owned, String message) {
        IllegalStateException failures = null;
        for (var resource : owned) {
            try { resource.close(); }
            catch (Exception failure) {
                if (failures == null) failures = new IllegalStateException(message);
                failures.addSuppressed(failure);
            }
        }
        if (failures != null) throw failures;
    }
}
