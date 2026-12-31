package dev.unifiedrenderer.integration;

import net.minecraft.client.Minecraft;

import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The render thread steps of a resource reload. The game drops every waiting render thread task when a world closes; a
 * lost reload step leaves the loading screen up forever. This remembers the steps that have not run and queues them again.
 */
public final class ReloadSteps implements Executor {
    private static final ConcurrentLinkedQueue<Step> WAITING = new ConcurrentLinkedQueue<>();
    private static volatile long restored;

    private final Minecraft game;

    public ReloadSteps(Minecraft game) { this.game = game; }

    @Override
    public void execute(Runnable work) {
        var step = new Step(work, new AtomicBoolean());
        WAITING.add(step);
        game.execute(step);
    }

    /** Queues the steps again that the game has dropped. One that is still queued runs once all the same. */
    public static void restore(Minecraft game) {
        for (var step : WAITING) {
            restored++;
            game.schedule(step);
        }
    }

    /** Steps that were waiting when a world closed. */
    public static long restored() { return restored; }

    private record Step(Runnable work, AtomicBoolean started) implements Runnable {
        @Override
        public void run() {
            if (!started.compareAndSet(false, true)) return;
            WAITING.remove(this);
            work.run();
        }

        // Two steps may hold equal work.
        @Override public boolean equals(Object other) { return this == other; }
        @Override public int hashCode() { return System.identityHashCode(this); }
    }
}
