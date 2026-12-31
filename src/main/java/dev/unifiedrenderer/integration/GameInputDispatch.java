package dev.unifiedrenderer.integration;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.renderer.StagedVertexBuffer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Scoped dispatch of the current rendered-world inputs. */
public final class GameInputDispatch {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    private static Consumer<MinecraftFrameInputs.Snapshot> listener;
    private static Consumer<MinecraftFrameInputs.Snapshot> preparedTerrainListener;
    private static BiConsumer<MinecraftFrameInputs.Snapshot, StagedVertexBuffer> preparedWorldListener;
    private static Consumer<MinecraftFrameInputs.Snapshot> sceneFinishedListener;
    public enum Boundary { BEFORE_SCENE, AFTER_SCENE, BEFORE_HUD }
    private static MinecraftFrameInputs.Snapshot active;
    private static Thread activeThread;
    private static Boundary activeBoundary;
    private static String failureReason;
    private GameInputDispatch() {}

    public static void setListener(Consumer<MinecraftFrameInputs.Snapshot> next) {
        validateListener(next);
        listener = next;
    }

    static void setPreparedWorldListener(BiConsumer<MinecraftFrameInputs.Snapshot, StagedVertexBuffer> next) {
        validateListener(next);
        preparedWorldListener = next;
    }

    static void setPreparedTerrainListener(Consumer<MinecraftFrameInputs.Snapshot> next) {
        validateListener(next);
        preparedTerrainListener = next;
    }

    static void setSceneFinishedListener(Consumer<MinecraftFrameInputs.Snapshot> next) {
        validateListener(next);
        sceneFinishedListener = next;
    }

    private static void validateListener(Object next) {
        RenderSystem.assertOnRenderThread();
        if (active != null && next != null) throw new IllegalStateException("Cannot replace an active world-input listener");
        if (next != null) failureReason = null;
    }

    /** Called before the verified render3dHud invocation, while world depth still represents the scene. */
    public static void worldInputsReady() {
        dispatch(listener, Boundary.BEFORE_HUD);
    }

    /** World feature geometry has uploaded, and the main scene graph has yet to record. */
    public static void worldFeaturesReady(StagedVertexBuffer staged) {
        var consumer = preparedWorldListener;
        if (consumer != null) dispatch(frame -> consumer.accept(frame, staged), Boundary.BEFORE_SCENE);
    }

    /** The game's world graph has yet to record and the current terrain buffers can be borrowed under their dispatcher lock. */
    public static void worldTerrainReady() {
        dispatch(preparedTerrainListener, Boundary.BEFORE_SCENE);
    }

    /** The world graph executed, and the prepared feature buffers are still borrowed from the current frame. */
    public static void worldSceneFinished() {
        dispatch(sceneFinishedListener, Boundary.AFTER_SCENE);
    }

    private static void dispatch(Consumer<MinecraftFrameInputs.Snapshot> consumer, Boundary boundary) {
        if (!MinecraftFrameInputs.captureEnabled() || consumer == null || failureReason != null) return;
        RenderSystem.assertOnRenderThread();
        var current = MinecraftFrameInputs.current();
        if (current.isEmpty()) return;
        if (active != null) throw new IllegalStateException("World-input dispatch must not reenter");
        active = current.orElseThrow();
        activeThread = Thread.currentThread();
        activeBoundary = boundary;
        try {
            consumer.accept(active);
        } catch (RuntimeException | LinkageError | AssertionError failure) {
            // A diagnostic consumer must not silently break vanilla rendering or publish stale inputs.
            failureReason = failure.getClass().getSimpleName() + ": " + failure.getMessage();
            LOGGER.warn("World-input consumer failed; further dispatch is disabled until replaced", failure);
        } finally {
            active = null;
            activeThread = null;
            activeBoundary = null;
        }
    }

    public static void requireActive(MinecraftFrameInputs.Snapshot snapshot) {
        Objects.requireNonNull(snapshot, "snapshot");
        RenderSystem.assertOnRenderThread();
        if (activeThread != Thread.currentThread() || active != snapshot
                || MinecraftFrameInputs.current().orElse(null) != snapshot)
            throw new IllegalStateException("Game inputs require this active world frame");
    }

    public static void requireActive(MinecraftFrameInputs.Snapshot snapshot, Boundary boundary) {
        requireActive(snapshot);
        if (activeBoundary != boundary) throw new IllegalStateException("Game inputs require the " + boundary + " boundary");
    }

    public static boolean isActive(MinecraftFrameInputs.Snapshot snapshot) {
        return snapshot != null && activeThread == Thread.currentThread() && active == snapshot
                && MinecraftFrameInputs.current().orElse(null) == snapshot;
    }

    public static String failureReason() { return failureReason; }
}
