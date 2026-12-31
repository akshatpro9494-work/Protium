package dev.unifiedrenderer.integration;

import java.util.concurrent.ForkJoinWorkerThread;

/**
 * Lets the render thread go first. At a chunk border Minecraft's workers start on every core at once; a render thread that
 * wakes up from waiting for the GPU then has to wait for one of them.
 */
public final class WorkerPriority {
    /** {@link Thread#NORM_PRIORITY} leaves the workers as they are. */
    private static final int PRIORITY = Integer.getInteger("unifiedrenderer.workerPriority", Thread.NORM_PRIORITY - 1);

    private WorkerPriority() {}

    /** Called by a worker that is about to build terrain. */
    public static void giveWay() {
        if (RenderMode.CURRENT.rendersNatively() && Thread.currentThread() instanceof ForkJoinWorkerThread worker && worker.getPriority() > PRIORITY)
            worker.setPriority(PRIORITY);
    }
}
