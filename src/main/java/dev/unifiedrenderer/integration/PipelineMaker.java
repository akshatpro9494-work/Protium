package dev.unifiedrenderer.integration;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** The background threads that make pipelines: the driver can take most of a second for one. */
final class PipelineMaker {
    /** While someone plays, and while a loading screen is up. */
    private static final int FEW = 2, MANY = Math.clamp(Runtime.getRuntime().availableProcessors() / 2, FEW, 10);
    private static ThreadPoolExecutor threads;
    private static int wanted = FEW;
    private static volatile boolean stopping;

    private PipelineMaker() {}

    static synchronized void execute(Runnable task) {
        if (threads == null) threads = new ThreadPoolExecutor(wanted, MANY, 5, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), work -> {
            var thread = new Thread(work, "Protium pipelines");
            thread.setDaemon(true);
            thread.setPriority(Thread.MIN_PRIORITY);
            return thread;
        });
        threads.execute(task);
    }

    /** Nobody plays meanwhile, so it may take the whole processor. */
    static synchronized void hurry(boolean now) {
        int number = now ? MANY : FEW;
        if (number == wanted) return;
        wanted = number;
        if (threads != null) threads.setCorePoolSize(number);
    }

    /** What still waits must end without a pipeline. */
    static boolean stopping() { return stopping; }

    /** Before the device goes: no pipeline is being made after this. */
    static synchronized void shutdown() {
        stopping = true;
        if (threads == null) return;
        threads.shutdown();
        try {
            if (!threads.awaitTermination(30, TimeUnit.SECONDS)) throw new IllegalStateException("A pipeline is still being made");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        threads = null;
    }
}
