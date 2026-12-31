package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.WorldState;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.level.CameraRenderState;
import net.minecraft.world.attribute.EnvironmentAttributes;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;

import java.util.Objects;
import java.util.Optional;

/**
 * Detached inputs captured from the exact projection uploaded for a vanilla world render.
 * Native matrices are reversed-Z camera-relative renderer inputs, not legacy OpenGL uniforms.
 */
public final class MinecraftFrameInputs {
    private static final boolean ENABLED = RenderMode.feature("unifiedrenderer.captureFrameInputs");
    private static HistoryTracker history;
    private static Snapshot current;
    private static int currentProjectionProperties,currentViewRotationProperties;
    private static Matrix4f currentShake;
    private static boolean frameStarted;
    private static int capturesThisFrame;
    private static String unavailable = ENABLED ? "No rendered frame has been captured" : "Frame-input capture is disabled";

    private MinecraftFrameInputs() { }

    /** Detached previous rendered input; matrices use JOML's column-major component order. */
    public record Previous(long frameSequence, long gameTime, double cameraX, double cameraY, double cameraZ,
                           float[] projection, float[] viewRotation) {
        public Previous {
            if (frameSequence <= 0) throw new IllegalArgumentException("Previous frame sequence must be positive");
            finite(cameraX, cameraY, cameraZ);
            projection = matrix(projection, "previous projection");
            viewRotation = matrix(viewRotation, "previous view rotation");
        }
        @Override public float[] projection() { return projection.clone(); }
        @Override public float[] viewRotation() { return viewRotation.clone(); }
    }

    /**
     * Raw native-frame meanings. gameTime is the extracted total tick count; defaultClockTime is a
     * separate world clock. View rotation includes vanilla's bob/hurt/portal transforms and
     * excludes absolute camera translation, which is retained separately as doubles.
     */
    public record Snapshot(long frameSequence, long worldEpoch, long gameTime, long defaultClockTime,
                           boolean fixedTimeDimension, String dimension, int width, int height,
                           float worldPartialTick, float cameraPartialTick,
                           double cameraX, double cameraY, double cameraZ,
                           float xRotDegrees, float yRotDegrees, float rainLevel, float thunderLevel,
                           float weatherIntensity, float sunAngleRaw, float moonAngleRaw,
                           float starBrightness, float rainBrightness, float blockLightFactor,
                           float skyLightFactor, float brightness, float darknessScale,
                           float nearClip, float farClip, boolean zeroToOneDepth, boolean reversedZ,
                           float[] projection, float[] inverseProjection,
                           float[] viewRotation, float[] inverseViewRotation, Optional<Previous> previous) {
        public Snapshot {
            if (frameSequence <= 0 || worldEpoch <= 0)
                throw new IllegalArgumentException("Frame sequence and world epoch must be positive");
            dimension = MinecraftFrameInputs.dimension(dimension);
            if (width <= 0 || height <= 0) throw new IllegalArgumentException("Viewport dimensions must be positive");
            finite(cameraX, cameraY, cameraZ);
            finite(worldPartialTick, cameraPartialTick, xRotDegrees, yRotDegrees, rainLevel, thunderLevel,
                    weatherIntensity, sunAngleRaw, moonAngleRaw, starBrightness, rainBrightness,
                    blockLightFactor, skyLightFactor, brightness, darknessScale, nearClip, farClip);
            if (nearClip <= 0 || farClip <= nearClip)
                throw new IllegalArgumentException("Native clip distances must be positive and ordered");
            projection = matrix(projection, "projection");
            inverseProjection = matrix(inverseProjection, "inverse projection");
            viewRotation = matrix(viewRotation, "view rotation");
            inverseViewRotation = matrix(inverseViewRotation, "inverse view rotation");
            previous = Objects.requireNonNull(previous, "previous");
            if (previous.isPresent() && previous.orElseThrow().frameSequence() >= frameSequence)
                throw new IllegalArgumentException("Previous frame must precede this frame");
        }
        @Override public float[] projection() { return projection.clone(); }
        @Override public float[] inverseProjection() { return inverseProjection.clone(); }
        @Override public float[] viewRotation() { return viewRotation.clone(); }
        @Override public float[] inverseViewRotation() { return inverseViewRotation.clone(); }
    }

    /**
     * Pure, thread-confined context/history sequencing. Synthetic identity tokens are allowed in
     * CPU tests. A missing render, replacement world, dimension or viewport change drops history; a tracker that keeps
     * its camera, as the pack's reference does, drops the previous frame only for another dimension.
     */
    public static final class HistoryTracker {
        private final Thread owner = Thread.currentThread();
        private long frameSequence, worldEpoch, lastPublishedFrame;
        private Object world;
        private String dimension;
        private int width, height;
        private Snapshot last;
        private final boolean keepsCamera;
        private Optional<Previous> previous = Optional.empty();
        private boolean begun, published;

        public HistoryTracker() { this(false); }
        public HistoryTracker(boolean keepsCamera) { this.keepsCamera = keepsCamera; }
        public void beginFrame(Object worldIdentity, String dimension, int width, int height) {
            checkThread();
            if (worldIdentity != null) {
                dimension = MinecraftFrameInputs.dimension(dimension);
                if (width <= 0 || height <= 0) throw new IllegalArgumentException("Viewport must be positive");
            } else if (dimension != null || width != 0 || height != 0) {
                throw new IllegalArgumentException("Absent world requires absent dimension and zero viewport");
            }
            long next = Math.incrementExact(frameSequence);
            boolean changed = world != worldIdentity
                    || !Objects.equals(this.dimension, dimension) || this.width != width || this.height != height;
            boolean gap = last != null && lastPublishedFrame != next - 1;
            if (keepsCamera) {
                if (changed && worldIdentity != null) worldEpoch = Math.incrementExact(worldEpoch);
                if (last != null && dimension != null && !dimension.equals(last.dimension())) last = null;
            } else if (changed || gap) {
                if (world != null || worldIdentity != null) worldEpoch = Math.incrementExact(worldEpoch);
                last = null;
            }
            frameSequence = next;
            world = worldIdentity; this.dimension = dimension; this.width = width; this.height = height;
            previous = last == null ? Optional.empty() : Optional.of(new Previous(last.frameSequence(), last.gameTime(),
                    last.cameraX(), last.cameraY(), last.cameraZ(), last.projection(), last.viewRotation()));
            begun = true; published = false;
        }
        public boolean matchesContext(Object identity, String dimension, int width, int height) {
            checkThread();
            return begun && !published && world == identity && Objects.equals(this.dimension, dimension)
                    && this.width == width && this.height == height;
        }
        public long frameSequence() { checkThread(); return frameSequence; }
        public long worldEpoch() { checkThread(); return worldEpoch; }
        public Optional<Previous> previous() { checkThread(); return previous; }

        public void publish(Snapshot snapshot) {
            checkThread(); Objects.requireNonNull(snapshot, "snapshot");
            if (!begun || world == null || published) throw new IllegalStateException("No unique active frame to publish");
            if (snapshot.frameSequence() != frameSequence || snapshot.worldEpoch() != worldEpoch
                    || !snapshot.dimension().equals(dimension) || snapshot.width() != width || snapshot.height() != height)
                throw new IllegalArgumentException("Snapshot does not match the active frame context");
            last = snapshot; lastPublishedFrame = frameSequence; published = true;
        }
        public void invalidate() {
            checkThread();
            if (!keepsCamera) last = null;
            previous = Optional.empty();
            if (world != null) worldEpoch = Math.incrementExact(worldEpoch);
            begun = false; published = false;
        }
        private void checkThread() {
            if (Thread.currentThread() != owner) throw new IllegalStateException("Frame history is thread-confined");
        }
    }

    public static boolean captureEnabled() { return ENABLED; }

    /** Must run at Minecraft.renderFrame HEAD, before a world projection can be uploaded. */
    public static void beginFrame() {
        if (!ENABLED) return;
        current = null; currentProjectionProperties = 0; currentViewRotationProperties = 0; frameStarted = false; capturesThisFrame = 0;
        try {
            RenderSystem.assertOnRenderThread();
            Minecraft minecraft = Minecraft.getInstance();
            var level = minecraft.level;
            if (level == null) {
                history().beginFrame(null, null, 0, 0);
                unavailable = "No client world is active";
            } else {
                var target = minecraft.gameRenderer.mainRenderTarget();
                history().beginFrame(level, DimensionSupport.id(level), target.width, target.height);
                unavailable = "No world projection was uploaded in the current render frame";
            }
            frameStarted = true;
        } catch (RuntimeException | LinkageError failure) {
            invalidate(failure);
        }
    }

    /**
     * Called only after ProjectionMatrixBuffer.getBuffer(actualProjection) returns successfully in
     * GameRenderer.renderLevel. It observes values without changing them or any game GPU resource.
     */
    public static void capture(GameRenderer renderer, Matrix4fc actualProjection) {
        if (!ENABLED) return;
        try {
            RenderSystem.assertOnRenderThread();
            if (!frameStarted) throw new IllegalStateException("Frame-input capture requires beginFrame first");
            if (++capturesThisFrame != 1) throw new IllegalStateException("Multiple world projections in one render frame are unsupported");
            Minecraft minecraft = Minecraft.getInstance();
            var level = Objects.requireNonNull(minecraft.level, "client world");
            GameRenderState game = renderer.gameRenderState();
            if (!WorldState.drawn(game))
                throw new IllegalStateException("Extracted frame is not marked for world rendering");
            var frame = game.levelRenderState;
            CameraRenderState camera = Objects.requireNonNull(frame.cameraRenderState, "camera render state");
            if (!camera.initialized) throw new IllegalStateException("Rendered camera is not initialized");
            var target = renderer.mainRenderTarget();
            String dimension = DimensionSupport.id(level);
            // A change after frame HEAD is withheld until the next beginFrame establishes its epoch.
            if (target.width <= 0 || target.height <= 0) throw new IllegalStateException("World target has no positive extent");
            if (!history().matchesContext(level, dimension, target.width, target.height))
                throw new IllegalStateException("World or viewport changed after frame HEAD; capture resumes in the next matching epoch");
            Matrix4f projection = new Matrix4f(Objects.requireNonNull(actualProjection, "projection"));
            Matrix4f rotation = new Matrix4f(Objects.requireNonNull(camera.viewRotationMatrix, "view rotation"));
            // The game shakes the projection. Packs expect a steady projection and the shake in the model view, as Iris gives them.
            Matrix4f shake = shake(projection, camera.projectionMatrix);
            if (shake != null) {
                projection = new Matrix4f(camera.projectionMatrix);
                rotation = shake.mul(rotation, new Matrix4f());
            }
            float[] p = components(projection), r = components(rotation);
            float[] inverseP = inverse(projection, "projection"), inverseR = inverse(rotation, "view rotation");
            var light = game.lightmapRenderState;
            // SkyRenderState is reused and deliberately leaves these fields untouched for NONE/END
            // skyboxes (and before a SkyRenderer exists). Resolve the actual current environment
            // instead, using the same camera probe, partial tick and units as normal sky extraction.
            var attributes = renderer.mainCamera().attributeProbe();
            float rain = level.getRainLevel(WorldState.partial(frame));
            float sunRadians = attributes.getValue(EnvironmentAttributes.SUN_ANGLE, WorldState.partial(frame))
                    * 0.017453292f;
            float moonRadians = attributes.getValue(EnvironmentAttributes.MOON_ANGLE, WorldState.partial(frame))
                    * 0.017453292f;
            float stars = attributes.getValue(EnvironmentAttributes.STAR_BRIGHTNESS, WorldState.partial(frame));
            Snapshot snapshot = new Snapshot(history().frameSequence(), history().worldEpoch(), frame.gameTime,
                    level.getDefaultClockTime(), level.dimensionType().hasFixedTime(), dimension, target.width, target.height,
                    WorldState.partial(frame), WorldState.cameraPartial(camera),
                    camera.pos.x, camera.pos.y, camera.pos.z, camera.xRot, camera.yRot,
                    rain, level.getThunderLevel(WorldState.partial(frame)),
                    frame.weatherRenderState.intensity, sunRadians, moonRadians, stars, 1f - rain,
                    light.blockFactor, light.skyFactor, light.brightness, light.darknessEffectScale,
                    0.05f, camera.depthFar, RenderSystem.getDevice().getDeviceInfo().isZZeroToOne(), true,
                    p, inverseP, r, inverseR, history().previous());
            history().publish(snapshot);
            currentProjectionProperties = projection.properties();
            currentViewRotationProperties = rotation.properties();
            currentShake = shake;
            current = snapshot; unavailable = "";
        } catch (RuntimeException | LinkageError failure) {
            invalidate(failure);
        }
    }

    /**
     * What view bobbing, damage and nausea put between the steady projection and the view, or null when they do nothing:
     * {@code drawn = steady * shake}.
     */
    static Matrix4f shake(Matrix4fc drawn, Matrix4fc steady) {
        if (drawn.equals(steady)) return null;
        var shake = new Matrix4f(steady).invert().mul(drawn);
        // Rotations, moves and scales only; the inverse leaves rounding in the last row.
        return shake.m03(0).m13(0).m23(0).m33(1).determineProperties();
    }

    /** The shake inside this frame's view rotation, which matrices uploaded by the game lack; null for none. */
    static Matrix4f shake(Snapshot snapshot) {
        if (!isCurrent(snapshot)) throw new IllegalArgumentException("The shake belongs to a different current frame");
        return currentShake;
    }

    public static Optional<Snapshot> current() {
        if (!ENABLED) return Optional.empty();
        RenderSystem.assertOnRenderThread();
        return Optional.ofNullable(current);
    }
    public static boolean isCurrent(Snapshot snapshot) {
        if (!ENABLED) return false;
        RenderSystem.assertOnRenderThread();
        return snapshot != null && snapshot == current && snapshot.frameSequence() == history().frameSequence();
    }
    /** Exact native JOML properties affect inverse rounding; available only for this live captured frame. */
    public static int projectionProperties(Snapshot snapshot) {
        RenderSystem.assertOnRenderThread();
        if (!isCurrent(Objects.requireNonNull(snapshot,"snapshot")))
            throw new IllegalArgumentException("Projection metadata belongs to a different current frame");
        return currentProjectionProperties;
    }
    public static String unavailableReason() { return unavailable; }
    /** Original view-matrix metadata, guarded by the same live-snapshot identity as projection metadata. */
    public static int viewRotationProperties(Snapshot snapshot) {
        RenderSystem.assertOnRenderThread();
        if(!isCurrent(Objects.requireNonNull(snapshot,"snapshot")))throw new IllegalArgumentException("View metadata belongs to a different current frame");
        return currentViewRotationProperties;
    }

    private static HistoryTracker history() {
        if (history == null) history = new HistoryTracker(RenderMode.CURRENT == RenderMode.PLAY);
        return history;
    }
    private static void invalidate(Throwable failure) {
        current = null; currentProjectionProperties = 0; currentViewRotationProperties = 0; frameStarted = false;
        try { if (history != null) history.invalidate(); }
        catch (RuntimeException historyFailure) { failure.addSuppressed(historyFailure); }
        String message = failure.getClass().getSimpleName() + ": " + failure.getMessage();
        unavailable = message.substring(0, Math.min(1024, message.length()));
    }
    private static float[] components(Matrix4fc value) {
        return matrix(value.get(new float[16]), "native matrix");
    }
    private static float[] inverse(Matrix4f value, String name) {
        float determinant = value.determinant();
        if (!Float.isFinite(determinant) || determinant == 0)
            throw new IllegalArgumentException("Native " + name + " is not invertible");
        return matrix(new Matrix4f(value).invert().get(new float[16]), "inverse " + name);
    }
    private static float[] matrix(float[] values, String name) {
        Objects.requireNonNull(values, name);
        if (values.length != 16) throw new IllegalArgumentException(name + " requires sixteen components");
        float[] result = values.clone();
        for (float value : result) if (!Float.isFinite(value))
            throw new IllegalArgumentException(name + " contains a non-finite component");
        return result;
    }
    private static String dimension(String value) {
        Objects.requireNonNull(value, "dimension");
        if (value.isBlank() || value.length() > 256) throw new IllegalArgumentException("Invalid dimension identity");
        return value;
    }
    private static void finite(double... values) {
        for (double value : values) if (!Double.isFinite(value)) throw new IllegalArgumentException("Non-finite native frame value");
    }
}
