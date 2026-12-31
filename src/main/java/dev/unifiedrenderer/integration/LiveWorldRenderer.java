package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.integration.features.hud.Panels;
import dev.unifiedrenderer.integration.features.minimap.Minimap;
import dev.unifiedrenderer.game.Textures;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.integration.far.FarDistance;
import dev.unifiedrenderer.integration.entities.HiddenEntities;
import dev.unifiedrenderer.integration.far.FarTerrain;
import dev.unifiedrenderer.integration.inputs.LegacyCameraInputs;
import dev.unifiedrenderer.integration.inputs.LegacyEnvironmentInputs;
import dev.unifiedrenderer.integration.plain.PlainFar;
import dev.unifiedrenderer.integration.plain.PlainTerrain;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.integration.scene.SceneInputSession;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs;
import dev.unifiedrenderer.integration.scene.TerrainMeshOwner;
import dev.unifiedrenderer.profiling.FrameTimeline;
import dev.unifiedrenderer.shader.ShaderPack;
import dev.unifiedrenderer.shader.options.SavedShaderOptions;
import dev.unifiedrenderer.shader.runtime.PackFramePlan;
import dev.unifiedrenderer.shader.runtime.PackDimension;
import dev.unifiedrenderer.shader.runtime.PackSource;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.PackShadowComputeProgram;
import dev.unifiedrenderer.shader.runtime.PackShadowRasterProgram;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.client.gui.screens.LevelLoadingScreen;
import net.minecraft.client.gui.screens.LoadingOverlay;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.ViewArea;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.data.AtlasIds;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.sun.management.OperatingSystemMXBean;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/**
 * PLAY mode: draws the world with the selected pack every frame from the running game.
 *
 * <p>Each game frame is either complete native output or ordinary vanilla output. Whatever prevents a native frame leaves
 * that frame to the game, and {@link LiveTransitions} says how much of the renderer survives it. Three sets of resources
 * have lives of their own: compiled programs stay for the whole session ({@link ProgramLibrary}), the renderer lives as
 * long as its world ({@link NativeWorldRenderer}), and everything window-sized as long as the window size
 * ({@link ScreenPasses}). A failure gets one automatic retry; a second one soon after leaves the world to the game until
 * the next resource reload.
 */
public final class LiveWorldRenderer {
    private static final LiveWorldRenderer INSTANCE = RenderMode.CURRENT == RenderMode.PLAY ? new LiveWorldRenderer() : null;
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    /** Requests for sections meshed before capture began are repeated after this long without progress. */
    private static final long SECTION_WAIT_NANOS = 5_000_000_000L;
    /** Of each frame the game draws while material maps load. */
    private static final long MATERIAL_NANOS = 10_000_000L;
    /** What a frame of the game may spend on the passes of the native renderer before that draws. */
    private static final long PREPARE_NANOS = 3_000_000, PREPARE_NANOS_COVERED = 30_000_000;
    /** So long the loading screen waits at most for the first picture once everything is compiled. */
    private static final long LONGEST_COVER = 12_000_000_000L;
    private static final long LONGEST_WAIT_FOR_LAND = 3_000_000_000L;
    /** Without shaders for this long the graphics card has lowered its clock. */
    private static final long COLD_NANOS = 1_000_000_000L;
    /** Of terrain for each chunk column within the distance, about. */
    private static final long TERRAIN_BYTES = 2560L << 10;
    /** A failure is tried again after this long, unless another one happened within the window before it. */
    private static final long RETRY_NANOS = 5_000_000_000L, REPEAT_WINDOW_NANOS = 60_000_000_000L;
    /** Shorter waits for the shaders are not worth a notice. */
    private static final long SILENT_NANOS = 3_000_000_000L;
    private static final int SMALLEST_WINDOW = 64;
    /** The end of the slider. */
    /** RAM that the rest of the computer should keep. */
    private static final long RAM_MARGIN = 1L << 30;

    /** Sections the game could draw and how many of them had no captured mesh, for the last frame and at worst. */
    public record Terrain(int visible, int casters, int visibleMissing, int castersMissing, int mostMissing) {}

    /** {@code failure} is the latest failure since the last reload; {@code failures} counts all of them. */
    public record Status(String vanillaReason, String failure, int failures, int compiledSets, long nativeFrames, long vanillaFrames, int screensBuilt, int renderersCreated,
                  int renderersRetired, int failedRetirements, Terrain terrain) {}

    private final GameShadowCasters casters = new GameShadowCasters();
    private final LiveFrameUniforms uniforms = new LiveFrameUniforms();
    private final LegacyCameraInputs.Tracker cameras = new LegacyCameraInputs.Tracker();
    private final LongOpenHashSet rebuildRequested = new LongOpenHashSet();
    private final List<NativeWorldRenderer> retiring = new ArrayList<>();
    private final PassTimer timer = PassTimer.requested();
    /** One per dimension visited, so a way back compiles nothing. */
    private final Map<PackDimension, ProgramLibrary<Source, NativeWorldRenderer.Programs>> libraries = new EnumMap<>(PackDimension.class);
    /** Dimensions whose programs were asked for since the last reload. */
    private final Set<PackDimension> requested = EnumSet.noneOf(PackDimension.class);
    /** The dimension of the open world, or of the last one. */
    private PackDimension dimension = PackDimension.OVERWORLD;
    private final ResizeGate window = new ResizeGate();
    private NativeWorldRenderer renderer;
    /** When the renderer or its window-sized part was created, until it draws; otherwise 0. */
    private long preparingSince;
    /** Terrain on the GPU that waits for the next renderer. */
    private ResidentTerrain stored;
    /** The world {@link #renderer} belongs to. */
    private ClientLevel world;
    private ViewArea sections;
    private Terrain terrain;
    private String failure, vanillaReason = "Starting", refusedWindow;
    private int refusedWidth, refusedHeight, fullAtDistance;
    private long progressAt, nativeFrames, vanillaFrames, failedAt, retryAt;
    private int screens, created, retired, failedRetirements, failures;
    /** Whether the renderer waits for {@link #retryAt} or, when that is zero, for a reload. */
    private boolean broken, closed;
    /** The game has built terrain that nobody copied, or whose copies went with a renderer. The view may turn to it at any time. */
    private boolean terrainLost;
    private volatile boolean packChanged;
    /** Null except shortly before the shaders start. */
    private GpuWarmUp warmUp;
    /** Whether only this mod itself still has to do something before the shaders start. */
    private boolean approaching, warmUpFailed;
    private long lastNative = System.nanoTime() - 2 * COLD_NANOS;
    /** When programs were asked for, until the player was told that it takes a while. */
    private long compilingSince;
    /** Whether the loading screen came already in this world, whether it is up and still has to wait, and since when it waits only for the first picture. */
    private boolean covered, cover, waits;
    private long compiledAt;
    /** Why the pack cannot be used, once the player knows. */
    private String told;
    /**
     * The game finished its own first load, and is replacing its resources since. Only {@link #reload()} ends that: the
     * overlay goes in the middle of a frame, whose world would still meet the old atlases and programs.
     */
    private boolean loaded, reloading;
    private boolean worldOpen;
    /** Fewest sections without a mesh since a renderer was wanted. */
    private int fewestMissing;

    private LiveWorldRenderer() {}

    /** Null unless this process plays. */
    public static LiveWorldRenderer instance() { return INSTANCE; }

    /** Before the game destroys its renderers; the device waits for the GPU before it goes. */
    public static void shutdown() {
        if (INSTANCE != null) {
            INSTANCE.close();
            // Not in close(): after stop() the game still draws frames with this.
            PlainTerrain.close();
            GameTerrainPages.close();
        }
        Minimap.close();
        // A capture makes pipelines in the background too.
        PipelineMaker.shutdown();
        if (INSTANCE == null || !RendererDiagnostics.vulkan()) return;
        PipelineStore.close(RendererDiagnostics.borrowedVulkanDevice().vkDevice());
        // Only with unifiedrenderer.passTimings; a scripted run writes its own file.
        if (FrameTimeline.ENABLED) try {
            FrameTimeline.write(Minecraft.getInstance().gameDirectory.toPath().resolve("pass-timeline.csv"));
        } catch (IOException failure) {
            LOGGER.error("Writing the pass times failed", failure);
        }
        LOGGER.info("Native renderer shut down after {} native and {} vanilla frames; {} of {} renderers were already retired; pipelines with settled uniforms: {}; others: {}; the driver made {}",
                INSTANCE.nativeFrames, INSTANCE.vanillaFrames, INSTANCE.retired, INSTANCE.created, SettledPipeline.statistics(), EarlyPipeline.statistics(), PipelineStore.statistics());
    }

    /** Shadow casters outside the view also need meshes. */
    public ObjectArrayList<RenderSection> sectionsToCompile(LevelRenderer level) {
        return casters.includeForCompilation(level, level.visibleSections());
    }

    /** Once per game frame, before the game submits. */
    public void tick() {
        timer.gameDone();
        PlainTerrain.endFrame();
        retiring.removeIf(old -> {
            if (!old.retired()) return false;
            retired++;
            if (!old.cleanupSucceeded()) failedRetirements++;
            return true;
        });
        if (worldOpen != (Minecraft.getInstance().level != null)) {
            worldOpen = !worldOpen;
            if (!worldOpen) {
                FarTerrain.end();
                Panels.left();
                HiddenEntities.left();
            }
        }
        if (closed) return;
        try {
            finishTerrainBuilds();
            if (reloadingNow()) {
                reloading |= loaded;
                if (reloading) {
                    retire();
                    dropTerrain();
                    MaterialTextures.release();
                }
            } else {
                loaded = true;
                if (packChanged && !reloading) {
                    retire();
                    dropTerrain();
                    MaterialTextures.release();
                    reload();
                } else if (reloading) reload();
            }
            if (reloading) return;
            if (Offload.ENABLED) {
                boolean drawsPack = !broken && fullAtDistance == 0 && Minecraft.getInstance().level != null && SceneInputSession.current().isPresent();
                GameTerrainPages.tick(drawsPack, renderer != null ? 0 : VideoMemory.RENDERER_BYTES + terrainToCome());
            }
            if (broken) {
                if (retryAt == 0 || System.nanoTime() < retryAt) return;
                LOGGER.info("Trying native rendering again");
                recover();
            }
            var level = Minecraft.getInstance().level;
            enter(level);
            if (!requested.contains(dimension)) {
                if (SceneInputSession.current().isEmpty()) {
                    withoutPackReason();
                    PlainTerrain.tick();
                    return;
                }
                requestPrograms();
                GameInputDispatch.setPreparedTerrainListener(this::record);
            }
            cover(level);
            warmUp(level);
            if (!cover && programs() == null && compilingSince != 0 && level != null && System.nanoTime() - compilingSince > SILENT_NANOS) {
                compilingSince = 0;
                PlayerNotice.show("The shaders are being compiled. That can take a minute the first time; until then the world is drawn without them.");
            }
            if (SceneTerrainInputs.failureReason() != null) throw new IllegalStateException("Terrain capture: " + SceneTerrainInputs.failureReason());
            if (GameInputDispatch.failureReason() != null) throw new IllegalStateException("Frame: " + GameInputDispatch.failureReason());
            if (fullAtDistance != 0 && Minecraft.getInstance().options.getEffectiveRenderDistance() < fullAtDistance) fullAtDistance = 0;
            if (level != null && fullAtDistance == 0) {
                SceneTerrainInputs.selectWholeWorld(level);
                if (terrainLost) Minecraft.getInstance().levelExtractor.allChanged();
                terrainLost = false;
            }
        } catch (RuntimeException | LinkageError | AssertionError cause) {
            fail(cause);
        }
    }

    /**
     * While the game waits for its server to stop it draws no level, so nothing empties the terrain staging buffer.
     * Section builds then retry a full buffer forever, on the threads the server needs for saving its chunks.
     */
    public static void finishTerrainBuilds() {
        var mc = Minecraft.getInstance();
        var dispatcher = mc.level == null ? mc.levelRenderer.sectionRenderDispatcher() : null;
        if (dispatcher == null) return;
        dispatcher.clearCompileQueue();
        dispatcher.lock();
        try { dispatcher.uploadTerrainBuffersToGpu(); }
        finally { dispatcher.unlock(); }
    }

    /** A world opens in the middle of a frame, so its first frame can come before the next tick. */
    private void enter(ClientLevel level) {
        if (level == world) return;
        leave();
        if (level == null) coolDown();
        world = level;
        if (level != null) dimension = DimensionSupport.of(level);
    }

    private void requestPrograms() {
        requested.add(dimension);
        compilingSince = System.nanoTime();
        GpuWarmUp.load();
        libraries.computeIfAbsent(dimension, unused -> new ProgramLibrary<>(LiveWorldRenderer::key, LiveWorldRenderer::compile)).request(Source.of(dimension));
    }

    /** Shows the loading screen once in each world, unless the shaders draw at once. */
    private void cover(ClientLevel level) {
        // The screen itself only reads what is found out here: a failed compile must end in this tick and not in its drawing.
        waits = waitsForShaders();
        if (covered || !waits || !Setting.LOADING_SCREEN.on()) return;
        var gui = Minecraft.getInstance().gui;
        if (gui.overlay() != null) return;
        covered = cover = true;
        PipelineMaker.hurry(true);
        long coveredAt = System.nanoTime();
        gui.setOverlay(new ShaderLoadingScreen(new ShaderLoadingScreen.Loading() {
            private long landSince;

            @Override public float progress() {
                return compiledAt == 0 ? .75f * ProgramWork.progress() : renderer == null ? .75f : .75f + .25f * renderer.prepared();
            }

            @Override public boolean done() {
                if (cover && waits && !broken && !closed && !reloading && !packChanged && world != null) return false;
                cover = false;
                PipelineMaker.hurry(false);
                return true;
            }

            /** A paused server sends no land, so the game goes on until some is there: otherwise a new world would appear only after the shaders. */
            @Override public boolean pausing() {
                if (compiledAt != 0 || Minecraft.getInstance().gui.screen() != null) return false;
                long now = System.nanoTime();
                if (landSince == 0 && landInView()) landSince = now;
                return landSince != 0 && now - landSince > 1_000_000_000L || now - coveredAt > LONGEST_WAIT_FOR_LAND;
            }
        }));
    }

    private static boolean landInView() {
        for (var section : Minecraft.getInstance().levelRenderer.visibleSections()) if (section.getSectionMesh().hasRenderableLayers()) return true;
        return false;
    }

    /** Whether nothing but time stands between the open world and its first picture with shaders. */
    private boolean waitsForShaders() {
        if (closed || broken || packChanged || world == null || fullAtDistance != 0 || refusedWindow != null || !requested.contains(dimension)
                || Minecraft.getInstance().options.improvedTransparency().get() || renderer != null && renderer.started()) return false;
        if (programs() == null) {
            compiledAt = 0;
            return true;
        }
        long now = System.nanoTime();
        if (compiledAt == 0) compiledAt = now;
        return now - compiledAt < LONGEST_COVER;
    }

    /** The programs of the current dimension, or null while they are missing. */
    private NativeWorldRenderer.Programs programs() { return requested.contains(dimension) ? libraries.get(dimension).ready() : null; }

    /** Frees the renderer and drops every reference to the world it drew. */
    private void leave() {
        if (renderer != null) LOGGER.info("Native rendering leaves its world");
        approaching = false;
        retire();
        dropTerrain();
        casters.clear();
        sections = null;
        covered = cover = false;
        fullAtDistance = 0;
        SceneTerrainInputs.selectShadowCasters(null, java.util.Set.of());
        vanillaReason = "No world is open";
    }

    /** The overlay outlives every path of a reload, also a failed one that the game answers with another reload. */
    private static boolean reloadingNow() { return Minecraft.getInstance().gui.overlay() instanceof LoadingOverlay; }

    /** Textures, models and terrain are new. Reads the pack and its options again; programs whose sources did not change stay. */
    private void reload() {
        reloading = false;
        packChanged = false;
        GameAtlasInputs.reset();
        recover();
        failure = null;
        failedAt = 0;
        fullAtDistance = 0;
        refusedWindow = null;
        covered = cover = false;
        vanillaReason = "Reloading";
        PlainTerrain.resourcesChanged();
        SceneInputSession.reinstall();
        requested.clear();
        if (SceneInputSession.current().isPresent()) requestPrograms();
        else withoutPack();
    }

    /** The game draws the world and nothing about it is recorded. */
    private void withoutPack() {
        coolDown();
        GameInputDispatch.setPreparedTerrainListener(null);
        SceneTerrainInputs.selectShadowCasters(null, java.util.Set.of());
        casters.clear();
        withoutPackReason();
    }

    /** A pack that cannot be used is no failure of the renderer: the world gets the game's own look, and the player is told why. */
    private void withoutPackReason() {
        String unusable = SceneInputSession.failureReason();
        vanillaReason = unusable == null ? "No shader pack is selected" : "The shader pack cannot be used: " + unusable;
        if (unusable != null && !unusable.equals(told) && Minecraft.getInstance().level != null) PlayerNotice.show("This shader pack cannot be used, so the world is drawn without it. Protium draws Complementary Unbound and Reimagined, also with Euphoria Patches. The log says more.");
        if (unusable == null || Minecraft.getInstance().level != null) told = unusable;
    }

    /** The game draws with OpenGL or on a card that this mod is not made for: it stays alone for this start. */
    static void withoutVulkan() { if (INSTANCE != null) INSTANCE.closed = true; }

    /** Once, when the player can see and read something. */
    public static void gameLoaded() {
        if (INSTANCE != null && !RendererDiagnostics.vulkan()) PlayerNotice.show(RendererDiagnostics.whyOff());
    }

    /** The player chose another pack or other options for it. Takes effect before the next frame, without loading the game's resources again. */
    public static void packChanged() { if (INSTANCE != null) INSTANCE.packChanged = true; }

    /** Clears what a failure latched on the way here. */
    private void recover() {
        broken = false;
        retryAt = 0;
        SceneTerrainInputs.clearFailure();
        GameInputDispatch.setPreparedTerrainListener(this::record);
    }

    private void close() {
        if (closed) return;
        closed = true;
        GameInputDispatch.setPreparedTerrainListener(null);
        SceneTerrainInputs.selectShadowCasters(null, java.util.Set.of());
        casters.clear();
        retire();
        dropTerrain();
        coolDown();
        MaterialTextures.release();
        libraries.values().forEach(ProgramLibrary::close);
        timer.close();
    }

    /** Stops native frames for good; {@link #idle()} turns true once the GPU has finished with them. */
    public void stop() { close(); }

    public boolean idle() { return renderer == null && retiring.isEmpty(); }

    public Status status() {
        return new Status(vanillaReason, failure, failures, libraries.values().stream().mapToInt(ProgramLibrary::compiled).sum(), nativeFrames, vanillaFrames, screens, created, retired, failedRetirements, terrain);
    }

    /** Live terrain and per-frame memory, or nothing while the game draws its own world. */
    public java.util.Map<String, Object> counts() {
        return renderer == null ? Map.of() : Map.of("residentTerrain", renderer.terrainStatistics(), "frameMemory", renderer.memoryStatistics());
    }

    PassTimer timer() { return timer; }

    /** Null while the game draws its own world. */
    NativeWorldRenderer renderer() { return renderer; }

    /** Everything the compiled programs depend on. */
    private record Source(PackSource programs, int shadowResolution) {
        static Source of(PackDimension dimension) {
            var selected = SceneInputSession.selected();
            return new Source(new PackSource(selected.pack(), selected.options(), SceneInputSession.environment(), dimension),
                    SceneInputSession.current().orElseThrow().shadowPolicies().get(dimension.id()).resolution());
        }
    }

    private static String key(Source source) throws IOException {
        var programs = source.programs();
        try (var pack = ShaderPack.open(programs.pack())) {
            return programs.pack().getFileName() + " " + pack.contentHash() + ' ' + PackPrepareProgram.hash(java.nio.file.Files.readAllBytes(programs.settings())) + ' '
                    + programs.dimension() + ' ' + source.shadowResolution() + ' '
                    // In an order that is the same in every start of the game.
                    + new java.util.TreeMap<>(programs.macros().values());
        }
    }

    private static NativeWorldRenderer.Programs compile(Source source, Runnable checkpoint) throws IOException {
        long began = System.nanoTime();
        var programs = source.programs();
        try (var held = ShaderPack.hold(programs.pack())) {
            var store = ProgramStore.ofGame();
            // Named after what is read now: the pack may have changed since the request.
            String key = key(source);
            try (var work = new ProgramWork(store.read(key), checkpoint)) {
                var parts = work.piece("frame", () -> PackFramePlan.parts(programs, source.shadowResolution()));
                var shadowWork = work.piece("shadow", () -> PackShadowRasterProgram.compileResident(programs));
                var computeWork = work.piece("light", () -> PackShadowComputeProgram.compile(programs));
                // Any size does here: the plan is worked out again for the window it meets.
                var world = NativeOverworldTargets.compile(parts.thenApply(found -> found.plan(2560, 1440)), programs, work);
                var shadow = ProgramWork.get(shadowWork);
                var pictures = ProgramWork.get(work.piece("pictures", () -> PackPictures.read(programs.pack(), shadow.textures())));
                var result = new NativeWorldRenderer.Programs(pictures, world, shadow, ProgramWork.get(computeWork));
                LOGGER.info("The shaders of {} are ready after {} ms, {}", programs.dimension(), (System.nanoTime() - began) / 1_000_000, work.anythingNew() ? "compiled" : "all stored earlier");
                // The settings are read again for each program; only what belongs to this key may be stored under it.
                if (work.anythingNew() && key(source).equals(key)) {
                    var pieces = work.pieces();
                    CompletableFuture.runAsync(() -> store.write(key, pieces));
                }
                return result;
            }
        } catch (IOException | CancellationException failure) {
            throw failure;
        } catch (RuntimeException unsupported) {
            throw new PackRefused(unsupported);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private void record(MinecraftFrameInputs.Snapshot frame) {
        GameInputDispatch.requireActive(frame, GameInputDispatch.Boundary.BEFORE_SCENE);
        if (closed) return;
        FrameTimeline.lap("game render");
        try {
            LiveTransitions.Vanilla reason;
            try { reason = tryRecord(frame); }
            catch (ResidentTerrain.BudgetExceeded full) { reason = full(frame, full.getMessage()); }
            if (reason != null) vanilla(reason);
        } catch (IOException | RuntimeException | LinkageError | AssertionError cause) {
            fail(cause);
        }
        FrameTimeline.lap("native");
    }

    private LiveTransitions.State state(MinecraftFrameInputs.Snapshot frame, boolean ready, boolean previousCamera) {
        var options = Minecraft.getInstance().options;
        int width = frame.width(), height = frame.height();
        boolean settled = window.settled(width, height, System.nanoTime());
        String refused = width < SMALLEST_WINDOW || height < SMALLEST_WINDOW ? "The window is too small"
                : refusedWidth == width && refusedHeight == height ? refusedWindow : null;
        return new LiveTransitions.State(reloading, true,
                !broken ? null : retryAt != 0 ? "Recovering from a failure" : "Failed; reload the resource packs to try again",
                options.improvedTransparency().get(), fullAtDistance == 0, ready, renderer != null && renderer.fits(width, height),
                settled, refused, previousCamera);
    }

    /** The shaders start soon, or a world opens and they can start in it: the card gets work until its clock is up. After a short gap it still is. */
    private void warmUp(ClientLevel level) {
        boolean opening = cover || Minecraft.getInstance().gui.screen() instanceof LevelLoadingScreen;
        if (!approaching && !(opening && (programs() != null || ProgramWork.progress() > .5f))) {
            if (level == null) coolDown();
            return;
        }
        if (!cold()) return;
        try {
            if (warmUp == null) warmUp = new GpuWarmUp();
            warmUp.step(opening);
        } catch (RuntimeException | LinkageError failure) {
            LOGGER.warn("The graphics card is not brought up to speed; the shaders may stutter at first", failure);
            warmUpFailed = true;
            coolDown();
        }
    }

    private boolean cold() { return !warmUpFailed && Setting.WARM_UP.on() && System.nanoTime() - lastNative > COLD_NANOS; }

    private void coolDown() {
        if (warmUp != null) warmUp.close();
        warmUp = null;
    }

    /** Records the frame, or returns why the game has to draw it. */
    private LiveTransitions.Vanilla tryRecord(MinecraftFrameInputs.Snapshot frame) throws IOException {
        approaching = false;
        var mc = Minecraft.getInstance();
        enter(mc.level);
        var level = mc.levelRenderer;
        // Every world frame counts for the previous camera, whoever draws it.
        var camera = cameras.capture(frame, (int) Math.ceil(FarTerrain.shown()), MinecraftFrameInputs.projectionProperties(frame));
        var programs = broken ? null : programs();
        var obstacle = LiveTransitions.decide(state(frame, programs != null, camera.hasPreviousCamera()));
        if (obstacle != null && (obstacle.keep() == LiveTransitions.Keep.NOTHING && programs() != null || broken || reloading)) {
            dropTerrain();
            return obstacle;
        }
        if (sections != level.viewArea()) {
            sections = level.viewArea();
            rebuildRequested.clear();
        }
        casters.select(level, frame);
        if (obstacle != null) {
            if (renderer == null) requestTerrain(mc, level, frame);
            return obstacle;
        }
        if (GameFeatureInputs.rejection() != null) return waiting(GameFeatureInputs.rejection());
        approaching = true;
        if (renderer == null) {
            if (!retiring.isEmpty()) return waiting("Releasing the previous renderer");
            if (!MaterialTextures.ready(programs.world().materials(), reserve(), MATERIAL_NANOS)) {
                requestTerrain(mc, level, frame);
                return waiting("Loading the material maps");
            }
        }
        var casting = casters.drawable();
        boolean beyond = renderer != null && renderer.started() && FarTerrain.frame(mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState, true);
        var seen = NativeWorldRenderer.mainViewSections(level, frame);
        if (beyond) seen = FarTerrain.near(seen);
        // Threads that finish a section need this lock too, so it is held only while their meshes are read.
        try (var lock = new SectionLock(level.sectionRenderDispatcher())) {
            var caster = new ArrayList<SceneTerrainInputs.MeshBinding>(casting.size());
            var visible = new ArrayList<SceneTerrainInputs.MeshBinding>(seen.size());
            int castersMissing = captured(mc, casting, caster);
            int visibleMissing = captured(mc, seen, visible);
            if (beyond) {
                var hidden = new ArrayList<SceneTerrainInputs.MeshBinding>();
                captured(mc, FarTerrain.hidden(), hidden);
                renderer.expect(hidden);
            }
            if (renderer == null || !renderer.started()) {
                boolean stored = store(visible, caster);
                if (!terrainComplete(visibleMissing + castersMissing) || !stored) return waiting("Capturing terrain");
            }
            if (renderer == null || !renderer.fits(frame.width(), frame.height())) {
                var refused = prepareWindow(programs, frame.width(), frame.height());
                if (refused != null) return refused;
            }
            if (preparingSince != 0) {
                if (!renderer.prepare(cover ? PREPARE_NANOS_COVERED : PREPARE_NANOS)) return waiting("Making pipelines");
                if (cold() && (warmUp == null || !warmUp.ready())) {
                    if (!renderer.started()) renderer.rehearse(frame, new NativeWorldRenderer.Terrain(caster, (layer, binding) -> true, visible));
                    return waiting("Bringing the graphics card up to speed");
                }
                // The pack's light propagation starts on an even frame.
                if (!renderer.started() && LegacyEnvironmentInputs.framemod2(GameRenderedEnvironment.captureFor(frame).environment().clock().frameCounter()) != 0)
                    return waiting(vanillaReason);
                LOGGER.info("Native rendering started at {}x{} ({} ms)", frame.width(), frame.height(), (System.nanoTime() - preparingSince) / 1_000_000);
                preparingSince = 0;
                coolDown();
            }
            terrain = new Terrain(visible.size() + visibleMissing, caster.size() + castersMissing, visibleMissing, castersMissing,
                    Math.max(visibleMissing, terrain == null ? 0 : terrain.mostMissing()));
            var atlas = Textures.view(mc.getAtlasManager().getAtlasOrThrow(AtlasIds.BLOCKS));
            var shadow = uniforms.shadow(frame, camera, atlas.getWidth(0), atlas.getHeight(0),
                    programs.world().shadowTargets().resolution(), Map.of());
            var scene = LiveFrameUniforms.scene(frame, shadow);
            FrameCheck.uniforms(scene.get(dev.unifiedrenderer.integration.scene.TerrainMeshInputs.Layer.SOLID));
            renderer.record(new NativeWorldRenderer.Inputs(level, frame, camera, uniforms.lightning(),
                    new NativeWorldRenderer.Terrain(caster, (layer, binding) -> true, visible, casters.blockEntities(), beyond), shadow, scene), lock::close);
        }
        FrameCheck.failIfAsked();
        nativeFrames++;
        lastNative = System.nanoTime();
        vanillaReason = null;
        return null;
    }

    /** Keeps the game's sections as they are until it is closed, once or more often. */
    private static final class SectionLock implements AutoCloseable {
        private SectionRenderDispatcher held;

        SectionLock(SectionRenderDispatcher sections) {
            sections.lock();
            held = sections;
        }

        @Override public void close() {
            if (held == null) return;
            held.unlock();
            held = null;
        }
    }

    /** Creates the renderer or fits it to the window; returns why that size cannot be used. */
    private LiveTransitions.Vanilla prepareWindow(NativeWorldRenderer.Programs programs, int width, int height) throws IOException {
        long start = System.nanoTime();
        try {
            if (renderer == null) {
                if (stored == null) stored = new ResidentTerrain(false);
                renderer = new NativeWorldRenderer(programs, FrameObserver.none(), timer, width, height, stored);
                stored = null;
                created++;
                terrain = null;
            } else renderer.resize(width, height);
        } catch (GameFrameResources.BudgetExceeded tooLarge) {
            refusedWidth = width;
            refusedHeight = height;
            refusedWindow = "A window of " + width + "x" + height + " needs more video memory than the renderer may use";
            return new LiveTransitions.Vanilla(refusedWindow, LiveTransitions.Keep.WORLD);
        }
        screens++;
        preparingSince = start;
        LOGGER.info("Native renderer created at {}x{} ({} ms)", width, height, (System.nanoTime() - start) / 1_000_000);
        return null;
    }

    /** What the player should know before choosing a distance. Asked now and then while the video settings are open. */
    public static MemoryForecast.Outlook outlook() {
        if (INSTANCE == null || !VideoMemory.known()) return MemoryForecast.Outlook.FINE;
        boolean shaders = SceneInputSession.current().isPresent();
        long room = VideoMemory.room() + terrainBytes() - (shaders && INSTANCE.renderer == null ? VideoMemory.RENDERER_BYTES : 0);
        long memory = ((OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean()).getFreeMemorySize() - RAM_MARGIN;
        return MemoryForecast.outlook(room, memory, shaders, FarDistance.possible() ? FarDistance.MOST : FarDistance.GAME, new MemoryForecast.Distant() {
            @Override public int near(int distance) { return FarDistance.near(distance); }
            @Override public int scale(int distance) { return FarDistance.scale(distance); }
        });
    }

    /** What the terrain of this mod and of the game takes on the card now. */
    public static long terrainBytes() {
        if (INSTANCE == null) return 0;
        return GameTerrainPages.cardBytes() + PlainFar.bytes() + (INSTANCE.renderer != null ? INSTANCE.renderer.terrainBytes() : INSTANCE.stored != null ? INSTANCE.stored.bytes() : 0);
    }

    /** The part of it that distant terrain takes. */
    public static long farBytes() { return PlainFar.bytes() + (INSTANCE == null || INSTANCE.renderer == null ? 0 : INSTANCE.renderer.farBytes()); }

    /** What the terrain usually takes on top of what is stored. */
    private long terrainToCome() {
        long distance = Minecraft.getInstance().options.getEffectiveRenderDistance();
        return Math.max(0, distance * distance * TERRAIN_BYTES - (stored == null ? 0 : stored.bytes()));
    }

    /**
     * What the material maps have to leave free. Too little of it costs time, not the picture. Maps can only be on the card,
     * terrain also outside it, so half of the terrain has to do for them.
     */
    private long reserve() { return VideoMemory.RENDERER_BYTES + (Offload.ENABLED ? terrainToCome() / 2 : terrainToCome()); }

    /** The world outgrew the video memory. Material maps go first when they hold enough to matter; without them the game draws. */
    private LiveTransitions.Vanilla full(MinecraftFrameInputs.Snapshot frame, String message) {
        LOGGER.warn("{}", message);
        if (MaterialTextures.bytes() >= renderer.terrainBytes() / 4 && MaterialTextures.makeRoom()) {
            stored = renderer.releaseTerrain();
            retire();
            return waiting("Making room for the terrain");
        }
        fullAtDistance = Minecraft.getInstance().options.getEffectiveRenderDistance();
        PlayerNotice.show("Too little video memory for " + fullAtDistance + " chunks with shaders; choose a lower render distance or smaller resource packs");
        stopCapturing();
        return LiveTransitions.decide(state(frame, true, true));
    }

    /** The game draws for good: its sections are no longer copied, and the copies go. */
    private void stopCapturing() {
        terrainLost = true;
        SceneTerrainInputs.selectShadowCasters(null, java.util.Set.of());
        if (sections == null) return;
        int distance = Minecraft.getInstance().options.getEffectiveRenderDistance() + 1;
        var center = sections.getCameraSectionPos();
        var at = new BlockPos.MutableBlockPos();
        for (int x = center.x() - distance; x <= center.x() + distance; x++) for (int z = center.z() - distance; z <= center.z() + distance; z++)
            for (int y = sections.minSectionY(); y <= sections.maxSectionY(); y++) {
                var section = sections.getRenderSectionAt(at.set(x << 4, y << 4, z << 4));
                if (section == null || !(section.getSectionMesh() instanceof CompiledSectionMesh mesh)) continue;
                var binding = ((TerrainMeshOwner) (Object) mesh).unifiedRenderer$terrainInputs();
                if (binding != null && binding.shadowMesh() != null) binding.shadowMesh().releaseVertices();
            }
    }

    private void dropTerrain() {
        if (stored != null) stored.close();
        stored = null;
    }

    private boolean store(List<SceneTerrainInputs.MeshBinding> visible, List<SceneTerrainInputs.MeshBinding> caster) {
        if (renderer != null) return renderer.store(visible, caster);
        if (stored == null) stored = new ResidentTerrain(false);
        return stored.store(visible, caster);
    }

    private static LiveTransitions.Vanilla waiting(String reason) { return new LiveTransitions.Vanilla(reason, LiveTransitions.Keep.ALL); }

    /** Rebuilds what the next renderer cannot draw yet while the pack still compiles, and stores the rest. */
    private void requestTerrain(Minecraft mc, net.minecraft.client.renderer.LevelRenderer level, MinecraftFrameInputs.Snapshot frame) {
        var dispatcher = level.sectionRenderDispatcher();
        dispatcher.lock();
        try {
            var caster = new ArrayList<SceneTerrainInputs.MeshBinding>();
            var visible = new ArrayList<SceneTerrainInputs.MeshBinding>();
            captured(mc, casters.drawable(), caster);
            captured(mc, NativeWorldRenderer.mainViewSections(level, frame), visible);
            store(visible, caster);
        } finally {
            dispatcher.unlock();
        }
    }

    /** A first native frame shows all of its terrain. Requests that brought nothing for a while are made again. */
    private boolean terrainComplete(int missing) {
        if (missing == 0) return true;
        long now = System.nanoTime();
        if (progressAt == 0 || missing < fewestMissing) {
            fewestMissing = missing;
            progressAt = now;
        } else if (now - progressAt >= SECTION_WAIT_NANOS) {
            LOGGER.info("Requesting {} terrain sections again", missing);
            rebuildRequested.clear();
            progressAt = 0;
        }
        return false;
    }

    /** Collects the captured meshes of {@code sections}; returns how many drawable ones have none yet and requests those. */
    private int captured(Minecraft mc, List<RenderSection> sections, List<SceneTerrainInputs.MeshBinding> into) {
        int missing = 0;
        for (var section : sections) {
            if (!(section.getSectionMesh() instanceof CompiledSectionMesh mesh) || !mesh.hasRenderableLayers()) continue;
            var binding = ((TerrainMeshOwner) (Object) mesh).unifiedRenderer$terrainInputs();
            // A mesh that only an earlier renderer had on the GPU has to be built again.
            if (binding != null && binding.publication().isPresent()
                    && (!binding.shadowMesh().released() || (renderer != null ? renderer.holds(binding) : stored != null && stored.holds(binding)))) {
                into.add(binding);
                if (!rebuildRequested.isEmpty()) rebuildRequested.remove(section.getSectionNode());
                continue;
            }
            if (binding == null || !binding.misplaced()) missing++;
            if (rebuildRequested.add(section.getSectionNode())) {
                var origin = section.getRenderOrigin();
                mc.levelExtractor.setSectionDirty(origin.getX() >> 4, origin.getY() >> 4, origin.getZ() >> 4);
            }
        }
        return missing;
    }

    private void vanilla(LiveTransitions.Vanilla decision) {
        vanillaFrames++;
        String reason = decision.reason();
        if (!reason.equals(vanillaReason)) LOGGER.info("The game draws its own world: {}", reason);
        vanillaReason = reason;
        timer.interrupted();
        switch (decision.keep()) {
            case ALL -> {}
            case WORLD -> { if (renderer != null) renderer.releaseScreen(); }
            case NOTHING -> retire();
        }
    }

    private void retire() {
        if (renderer == null) return;
        var old = renderer;
        renderer = null;
        preparingSince = 0;
        LOGGER.info("Native rendering ends; terrain at {} chunks: {}", Minecraft.getInstance().options.getEffectiveRenderDistance(), old.terrainStatistics());
        NativePresentation.withdraw();
        rebuildRequested.clear();
        progressAt = 0;
        retiring.add(old);
        old.close();
    }

    /** The programs of the selected pack cannot be made. Another try would end the same way. */
    private static final class PackRefused extends RuntimeException {
        PackRefused(RuntimeException cause) { super(cause); }
    }

    /** From now on as if no pack was selected, until the resources are loaded again or the pack changes. */
    private void refuse(PackRefused refused) {
        LOGGER.warn("The shader pack cannot be drawn; the world is drawn without it", refused.getCause());
        retire();
        dropTerrain();
        MaterialTextures.release();
        requested.clear();
        cover = false;
        SceneInputSession.refuse(refused.getCause());
        withoutPack();
    }

    private void fail(Throwable cause) {
        if (cause instanceof CompletionException && cause.getCause() != null) cause = cause.getCause();
        if (cause instanceof PackRefused refused) {
            if (RenderMode.CURRENT == RenderMode.PLAY) {
                refuse(refused);
                return;
            }
            cause = refused.getCause();
        }
        long now = System.nanoTime();
        boolean repeated = failedAt != 0 && now - failedAt < REPEAT_WINDOW_NANOS;
        failedAt = now;
        failures++;
        failure = cause.toString();
        broken = terrainLost = true;
        retryAt = repeated ? 0 : now + RETRY_NANOS;
        vanillaReason = "Failed";
        vanillaFrames++;
        LOGGER.error(repeated ? "Native rendering failed again; the game draws its own world until the resource packs are reloaded"
                : "Native rendering failed; the game draws its own world and native rendering is tried once more", cause);
        try {
            retire();
            dropTerrain();
            if (repeated) stopCapturing();
        } catch (RuntimeException | LinkageError cleanup) {
            failedRetirements++;
            LOGGER.error("Releasing the native renderer failed", cleanup);
        }
        // Without the maps the next attempt starts under other conditions, so it counts as a first one.
        if (!VideoMemory.fits(0) && MaterialTextures.makeRoom()) {
            failedAt = 0;
            retryAt = now + RETRY_NANOS;
        } else if (repeated) PlayerNotice.show("Drawing with shaders failed twice, so the game draws the world. Choose other shader options or press F3+T to try again.");
    }
}
