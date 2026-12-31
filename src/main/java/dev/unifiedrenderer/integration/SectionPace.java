package dev.unifiedrenderer.integration;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * How many sections are built at once. When a row of chunks comes into view, Minecraft starts a worker on every core for some
 * hundred small jobs, and for these few frames everything else takes twice as long. A row now gets less than half of the cores
 * and is there a moment later. When a world loads, thousands of sections wait and all cores work.
 */
public final class SectionPace {
    /** Sections waiting from which on all cores work; 0 leaves the workers to the game. */
    private static final int HURRY = Integer.getInteger("unifiedrenderer.sectionHurry", 1500);
    private static final int CALM = Math.max(2, Runtime.getRuntime().availableProcessors() * 2 / 5);
    public static final boolean ACTIVE = HURRY > 0 && RenderMode.CURRENT.rendersNatively();

    private final AtomicInteger running = new AtomicInteger();

    /** What the pace needs to know of the game's queue. */
    public interface Queue {
        int unifiedRenderer$waiting();
        boolean unifiedRenderer$ready();
    }

    /**
     * Runs the job, or leaves its section in the queue for a worker that is busy now.
     *
     * @param job takes the next section from the queue and builds it
     */
    public void run(Queue queue, Runnable job) {
        do {
            int now;
            do {
                now = running.get();
                if (now >= CALM && queue.unifiedRenderer$waiting() < HURRY) return;
            } while (!running.compareAndSet(now, now + 1));
            try {
                job.run();
            } finally {
                running.decrementAndGet();
            }
            // Whoever was sent away left its section before this looks.
        } while (running.get() < CALM && queue.unifiedRenderer$waiting() != 0 && queue.unifiedRenderer$ready());
    }
}
