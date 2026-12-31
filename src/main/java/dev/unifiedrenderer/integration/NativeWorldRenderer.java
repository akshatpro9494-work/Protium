package dev.unifiedrenderer.integration;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import dev.unifiedrenderer.shader.runtime.TracedReflections;
import dev.unifiedrenderer.integration.far.FarTerrain;
import dev.unifiedrenderer.integration.inputs.LegacyCameraInputs;
import dev.unifiedrenderer.integration.scene.GameFeatureInputs;
import dev.unifiedrenderer.integration.inputs.LegacyEnvironmentInputs;
import dev.unifiedrenderer.integration.scene.SceneTerrainInputs.MeshBinding;
import dev.unifiedrenderer.integration.scene.TerrainMeshInputs.Layer;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan;
import dev.unifiedrenderer.shader.ShaderCompilationAudit.UniformLayout;
import dev.unifiedrenderer.shader.runtime.FeatureProgram;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.PackShadowComputeProgram;
import dev.unifiedrenderer.shader.runtime.PackShadowRasterProgram;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import dev.unifiedrenderer.shader.runtime.TerrainMotion;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.chunk.ChunkSectionLayer;
import net.minecraft.client.renderer.chunk.CompiledSectionMesh;
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection;
import net.minecraft.core.BlockPos;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiPredicate;

/**
 * Records the pack's complete Overworld frame into the game's command stream and owns every pass and target it uses.
 *
 * <p>The renderer neither selects frames nor waits for the scene: a driver supplies one {@link Inputs} per native
 * game frame. Evidence leaves only through the {@link FrameObserver}. One instance serves one world and pack configuration
 * and owns what does not depend on the window; {@link ScreenPasses} holds the rest and follows the window through
 * {@link #resize}. {@link #close()} retires both on the game's submission timeline, after which {@link #retired()} turns
 * true.
 */
final class NativeWorldRenderer implements AutoCloseable {
    /**
     * Compiled stages of one pack configuration.
     *
     * @param shadowCompute null when the pack does not propagate light
     */
    record Programs(PackPictures pictures, NativeOverworldTargets.Configuration world,
                    PackShadowRasterProgram.Compiled shadow, PackShadowComputeProgram.Compiled shadowCompute) {
        Programs {
            String tree = world.treeHash(), settings = world.settingsHash();
            require(tree.equals(pictures.contentHash()) && tree.equals(shadow.shaderTreeSha256()) && settings.equals(shadow.settingsSha256())
                    && (shadowCompute == null || tree.equals(shadowCompute.shaderTreeSha256()) && settings.equals(shadowCompute.settingsSha256())),
                    "Persistent stage pack inputs differ");
        }
    }

    /** Uploaded sections in draw order, and the layers each one adds to the shadow pass. */
    /** @param blockEntities the meshes with block entities that the light sees; null where the shadow pass has to search */
    record Terrain(List<MeshBinding> casters, BiPredicate<Layer, MeshBinding> casts, List<MeshBinding> visible, List<CompiledSectionMesh> blockEntities, boolean beyond) {
        Terrain(List<MeshBinding> casters, BiPredicate<Layer, MeshBinding> casts, List<MeshBinding> visible) { this(casters, casts, visible, null, false); }
    }

    /** Everything one frame reads from the game. */
    record Inputs(LevelRenderer level, MinecraftFrameInputs.Snapshot frame, LegacyCameraInputs.Frame camera,
                  LegacyCameraInputs.Lightning lightning, Terrain terrain,
                  Map<Layer, Map<String, UniformBlockWriter.Value>> shadowUniforms,
                  Map<Layer, Map<String, UniformBlockWriter.Value>> sceneUniforms) {}

    // Observed in the Iris+Sodium reference: main-view terrain stops where a section's nearest horizontal point
    // is farther than the render distance from the camera; vanilla visibleSections() keeps the square corners.
    private static final boolean CYLINDRICAL_SECTION_CULL = Boolean.parseBoolean(System.getProperty("unifiedrenderer.cylindricalSectionCull", "true"));
    private static final boolean SHADOW_MODELS = RenderMode.feature("unifiedrenderer.persistentOverworldShadowModels");
    private static final boolean WATER_GEOMETRY_EVIDENCE = Boolean.getBoolean("unifiedrenderer.waterGeometryEvidence");

    private final Programs programs;
    private final NativeOverworldTargets.Configuration configuration;
    private final FrameObserver observer;
    private final PassTimer timer;
    private final FrameMemory memory = new FrameMemory();
    private final NativePackShadowRaster shadow;
    /** Null when the pack does not propagate light. */
    private final NativeShadowComputePass light;
    private final NativeGraphicsBindings.Limits limits;
    /** Null once released. */
    private ResidentTerrain sections;
    /** Terrain beyond the game's sections. Null while there is none. */
    private ResidentTerrain far;
    private final Map<String, String> stageStatus = new LinkedHashMap<>();
    /** Null between a changed window size and the next {@link #resize}. */
    private ScreenPasses screen;
    /** Replaced sets the GPU may still use. */
    private final List<ScreenPasses> replaced = new ArrayList<>();
    private int ordinal;
    /** Of the frame being recorded. */
    private NativePackTerrain.Water waterDraws;
    private long lastSequence;
    /** What reflections search in this frame, or 0. */
    private long structure;
    private int[] structureOffset = new int[3];
    private boolean closed;

    /** @param terrain becomes this renderer's own once the constructor returns */
    NativeWorldRenderer(Programs programs, FrameObserver observer, PassTimer timer, int width, int height, ResidentTerrain terrain) throws IOException {
        this.programs = programs;
        this.observer = observer;
        this.timer = timer;
        configuration = programs.world();
        shadow = new NativePackShadowRaster(programs.world().shadowTargets().resolution());
        light = programs.shadowCompute() == null ? null : new NativeShadowComputePass();
        try {
            shadow.initialize(programs.shadow(), programs.world().shadowTargets(), programs.pictures());
            if (light != null) {
                var device = new LinkedHashMap<String, Object>();
                light.initializeFromRaster(programs.shadowCompute(), shadow.storage(), shadow.fixed().noise(), device);
                observer.note("shadowComputeDevice", device);
            }
            limits = shadow.deviceLimits();
            screen = screen(width, height);
        } catch (IOException | RuntimeException | LinkageError failure) {
            try { ScreenPasses.closeAll(List.<AutoCloseable>of(this::retireLight, shadow, memory), "Could not release a renderer that never ran"); }
            catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        sections = terrain;
        sections.use(memory, programs.world().terrain().motion());
    }

    /** Hands the terrain over to the next renderer; this one can only be closed then. */
    ResidentTerrain releaseTerrain() {
        var kept = sections;
        sections = null;
        kept.use(null, TerrainMotion.UNKNOWN);
        dropFar();
        return kept;
    }

    private ScreenPasses screen(int width, int height) { return new ScreenPasses(configuration, width, height, shadow.fixed(), limits, observer); }

    private void retireLight() { if (light != null) light.retire(); }

    NativePackShadowRaster shadow() { return shadow; }
    NativeOverworldTargets targets() { return screen.targets; }
    NativePackTerrain terrain() { return screen.terrain; }

    boolean fits(int width, int height) { return screen != null && screen.fits(width, height); }

    /** Lets go of everything sized by the window; nothing can be recorded until {@link #resize}. */
    void releaseScreen() {
        if (screen == null) return;
        var old = screen;
        screen = null;
        replaced.add(old);
        old.close();
    }

    /** Starts over with cold history at another size. Shadow maps, light volumes and terrain stay. */
    void resize(int width, int height) {
        require(!closed, "The native renderer is retired");
        replaced.removeIf(ScreenPasses::retired);
        releaseScreen();
        screen = screen(width, height);
    }

    private ResidentTerrain.Frame far(MinecraftFrameInputs.Snapshot frame, boolean wanted) {
        if (!wanted) {
            dropFar();
            return null;
        }
        if (far == null) {
            far = new ResidentTerrain(false, true);
            far.use(memory, programs.world().terrain().motion());
        }
        if (FarTerrain.closedSome()) far.left();
        far.expect(FarTerrain.coming());
        var drawn = far.prepare(frame, List.of(), (layer, binding) -> false, FarTerrain.visible());
        FarTerrain.full(far.full());
        return drawn;
    }

    /** It is built again for the next renderer: what is on the card has no copy. */
    private void dropFar() {
        if (far == null) return;
        far.close();
        far = null;
        FarTerrain.end();
    }

    /** Sections of the game that are not in the picture yet. */
    void expect(List<MeshBinding> meshes) { sections.expect(meshes); }

    /** Before the first frame: takes terrain that has arrived since. @return whether that is all of it */
    boolean store(List<MeshBinding> visible, List<MeshBinding> casters) { return sections.store(visible, casters); }
    /** Memory and upload totals of the terrain that stays on the GPU. */
    boolean holds(MeshBinding binding) { return sections.holds(binding); }
    long terrainBytes() { return sections.bytes() + farBytes(); }
    long farBytes() { return far == null ? 0 : far.bytes(); }
    Map<String, Object> farStatistics() { return far == null ? Map.of() : far.statistics(); }
    Map<String, Object> terrainStatistics() { return sections == null ? Map.of() : sections.statistics(); }
    /** Reused per-frame buffers and cached descriptor sets. */
    Map<String, Object> memoryStatistics() { return memory.statistics(); }
    Object diagnosticBuffers() { return observer.buffers.receipt(); }
    /** Fullscreen passes in execution order; complete after the first frame. */
    Collection<NativeOverworldFullscreen> passes() { return screen.fullscreen.values(); }

    /** Records one frame and returns its receipt. Frames the game drew itself in between only make the history older. */
    Map<String, Object> record(Inputs inputs) throws IOException { return record(inputs, () -> {}); }

    /** @param terrainRead runs as soon as the meshes of {@code inputs} may be released by the threads that build sections */
    Map<String, Object> record(Inputs inputs, Runnable terrainRead) throws IOException {
        require(!closed && screen != null, "The native renderer is retired or has no window");
        var frame = inputs.frame();
        var targets = screen.targets;
        var solid = inputs.sceneUniforms().get(Layer.SOLID);
        var rendered = GameRenderedEnvironment.captureFor(frame);
        var clock = rendered.environment().clock();
        if (ordinal == 0) describe(frame, solid);
        else {
            require(lastSequence < frame.frameSequence(), "Native frames must follow each other");
            shadow.clearStorageForFrame();
        }
        timer.beginFrame();
        var receipt = new LinkedHashMap<String, Object>();
        receipt.put("sequence", frame.frameSequence());
        receipt.put("epoch", frame.worldEpoch());
        receipt.put("frameCounter", clock.frameCounter());
        receipt.put("framemod2", LegacyEnvironmentInputs.framemod2(clock.frameCounter()));
        receipt.put("framemod8", clock.framemod8());
        receipt.put("frameTimeCounter", clock.frameTimeCounter());
        receipt.put("lightningSample", inputs.lightning());
        receipt.put("isEyeInWater", ((UniformBlockWriter.IntValue) rendered.sceneValuesFor(frame).get("isEyeInWater")).components()[0]);

        var fog = ((UniformBlockWriter.FloatValue) solid.get("fogColor")).components();
        targets.beginFrame(new RenderGraphPlan.ColorClear(fog[0], fog[1], fog[2], 1), frame.frameSequence());
        var geometry = sections.prepare(frame, inputs.terrain().casters(), inputs.terrain().casts(), inputs.terrain().visible());
        geometry.beyond(far(frame, inputs.terrain().beyond()));
        waterDraws = screen.terrain.waterDraws(frame, geometry);
        terrainRead.run();
        var cells = sections.reflected(frame);
        structure = cells == null || !TracedReflections.used() ? 0 : cells.address();
        if (cells != null) {
            structureOffset = cells.offset((int) Math.floor(frame.cameraX()), (int) Math.floor(frame.cameraY()), (int) Math.floor(frame.cameraZ()));
            timer.mark("cells");
        }
        recordShadow(inputs, geometry, receipt);
        var ran = new ArrayList<String>();
        for (var stage : screen.schedule.stages()) {
            var result = record(stage.name(), inputs, geometry, rendered);
            timer.mark(stage.name());
            receipt.put(stage.name(), result);
            // A scene stage without anything to draw says so.
            if (!result.containsKey("status") || "LIVE".equals(result.get("status"))) ran.add(stage.name());
        }
        receipt.put("historyPublication", targets.publishHistory());
        timer.mark("history");
        memory.endFrame();

        receipt.put("executedOrder", ran);
        ran.forEach(name -> stageStatus.put(name, "LIVE"));
        timer.endFrame();
        NativePresentation.offer(targets, ordinal, screen.schedule.stages(), ran);
        lastSequence = frame.frameSequence();
        ordinal++;
        return receipt;
    }

    /** Records one stage of the schedule. */
    private Map<String, Object> record(String stage, Inputs inputs, ResidentTerrain.Frame geometry, GameRenderedEnvironment.Frame rendered) throws IOException {
        var frame = inputs.frame();
        var targets = screen.targets;
        var terrain = screen.terrain;
        var solid = inputs.sceneUniforms().get(Layer.SOLID);
        var translucent = inputs.sceneUniforms().get(Layer.TRANSLUCENT);
        return switch (stage) {
            case OverworldFrameSchedule.SKY -> sky().record(memory, inputs.level(), frame, solid, rendered);
            case OverworldFrameSchedule.TERRAIN_SOLID -> terrain.record(memory, geometry, Layer.SOLID, inputs.sceneUniforms());
            case OverworldFrameSchedule.TERRAIN_CUTOUT -> terrain.record(memory, geometry, Layer.CUTOUT, inputs.sceneUniforms());
            case OverworldFrameSchedule.MODELS -> models().record(memory, targets, frame, solid);
            case OverworldFrameSchedule.DEPTH_PRE_HAND -> {
                screen.inputs.followCenterDepth(rendered.environment().clock().frameTime());
                targets.publishHandFreeDepth();
                yield Map.of();
            }
            case OverworldFrameSchedule.HAND -> hand().record(memory, targets, frame, solid);
            case OverworldFrameSchedule.DEPTH_OPAQUE -> {
                targets.publishOpaqueDepth();
                yield Map.of();
            }
            case OverworldFrameSchedule.TRANSLUCENT_MODELS -> models().recordTranslucent(memory, targets, frame, translucent, GameFeatureInputs.Phase.TRANSLUCENT);
            case OverworldFrameSchedule.WATER -> {
                if (ordinal == 0 && WATER_GEOMETRY_EVIDENCE && observer.enabled()) observer.note("waterRoster", waterRoster(inputs.level(), frame));
                yield terrain.recordWater(memory, waterDraws, geometry, translucent);
            }
            case OverworldFrameSchedule.AFTER_TERRAIN -> models().recordTranslucent(memory, targets, frame, translucent, GameFeatureInputs.Phase.AFTER_TERRAIN);
            case OverworldFrameSchedule.CLOUDS -> clouds().record(memory, inputs.level(), frame, solid);
            case OverworldFrameSchedule.WEATHER -> weather().record(memory, inputs.level(), frame, solid);
            case OverworldFrameSchedule.SEE_THROUGH -> models().recordTranslucent(memory, targets, frame, translucent, GameFeatureInputs.Phase.SEE_THROUGH);
            case OverworldFrameSchedule.HAND_WATER -> hand().recordTranslucent(memory, targets, solid);
            default -> ofParticles(stage) ? particles(NativePackParticles.Route.forStage(stage)).record(memory, frame, solid) : fullscreen(stage).record(memory, solid, structure, structureOffset);
        };
    }

    private static boolean ofParticles(String stage) { return stage.startsWith("particles") || stage.equals(OverworldFrameSchedule.WORLD_BORDER); }

    /**
     * Creates the passes of the first frame while the game still draws, for at most about {@code nanos} each time, and lets
     * their pipelines be made in the background. Without this the first frame does all of it.
     *
     * @return whether that frame can come without waiting for the driver
     */
    boolean prepare(long nanos) throws IOException {
        if (started()) return prepareScreen(nanos);
        shadow.prepare();
        return prepareScreen(nanos) && shadow.ready() && (light == null || light.ready());
    }

    /** From 0 to 1. While the window changes there is no screen for some frames. */
    float prepared() { return screen == null ? 0 : (float) screen.prepared / Math.max(1, screen.schedule.stages().size()); }

    private boolean prepareScreen(long nanos) throws IOException {
        long end = System.nanoTime() + nanos;
        var stages = screen.schedule.stages();
        while (screen.prepared < stages.size()) {
            if (System.nanoTime() >= end) return false;
            String stage = stages.get(screen.prepared).name();
            switch (stage) {
                case OverworldFrameSchedule.SKY -> sky();
                case OverworldFrameSchedule.TERRAIN_SOLID, OverworldFrameSchedule.TERRAIN_CUTOUT, OverworldFrameSchedule.WATER,
                     OverworldFrameSchedule.DEPTH_PRE_HAND, OverworldFrameSchedule.DEPTH_OPAQUE -> {}
                case OverworldFrameSchedule.MODELS, OverworldFrameSchedule.TRANSLUCENT_MODELS, OverworldFrameSchedule.AFTER_TERRAIN,
                     OverworldFrameSchedule.SEE_THROUGH -> models();
                case OverworldFrameSchedule.HAND, OverworldFrameSchedule.HAND_WATER -> hand();
                case OverworldFrameSchedule.CLOUDS -> clouds();
                case OverworldFrameSchedule.WEATHER -> weather();
                default -> {
                    if (ofParticles(stage)) particles(NativePackParticles.Route.forStage(stage));
                    else fullscreen(stage);
                }
            }
            screen.prepared++;
        }
        return screen.ready();
    }

    /**
     * Does the terrain work of a first frame while the game still draws, and draws nothing. That frame then finds most of it done and
     * its code compiled by Java; otherwise it takes 90 ms, in which the graphics card waits and lowers its clock again.
     */
    void rehearse(MinecraftFrameInputs.Snapshot frame, Terrain terrain) {
        require(!closed && screen != null, "The native renderer is retired or has no window");
        var geometry = sections.prepare(frame, terrain.casters(), terrain.casts(), terrain.visible());
        geometry.beyond(null);
        screen.terrain.waterDraws(frame, geometry);
        sections.reflected(frame);
        sections.undrawn();
        memory.endFrame();
    }

    /** Whether it has drawn a frame. */
    boolean started() { return ordinal > 0; }

    private NativePackSky sky() {
        if (screen.sky == null) screen.sky = new NativePackSky(configuration.sky(), screen.targets, screen.inputs, limits, observer);
        return screen.sky;
    }

    private NativePackClouds clouds() {
        if (screen.clouds == null) screen.clouds = new NativePackClouds(configuration.clouds(), screen.targets, screen.inputs, limits, observer);
        return screen.clouds;
    }

    private NativePackWeather weather() {
        if (screen.weather == null) screen.weather = new NativePackWeather(configuration.weather(), screen.targets, screen.inputs, limits, observer);
        return screen.weather;
    }

    private NativeOpaqueBlocks models() {
        if (screen.models == null) screen.models = new NativeOpaqueBlocks(configuration.features(), screen.targets, screen.inputs, limits, observer);
        return screen.models;
    }

    private NativePackHand hand() {
        if (screen.hand == null) screen.hand = new NativePackHand(models().features(), observer);
        return screen.hand;
    }

    private NativePackParticles particles(NativePackParticles.Route route) {
        return screen.particles.computeIfAbsent(route, key ->
                new NativePackParticles(configuration.particles(), screen.targets, screen.inputs, limits, observer, key));
    }

    private NativeOverworldFullscreen fullscreen(String name) throws IOException {
        var pass = screen.fullscreen.get(name);
        if (pass != null) return pass;
        pass = new NativeOverworldFullscreen(name, screen.targets, screen.inputs, configuration.fullscreen().get(name), limits, observer);
        screen.fullscreen.put(name, pass);
        if (observer.enabled()) pass.enableCoverageProof(observer.frames());
        return pass;
    }

    private void recordShadow(Inputs inputs, ResidentTerrain.Frame geometry, Map<String, Object> receipt) throws IOException {
        var targets = screen.targets;
        var frame = inputs.frame();
        if (!programs.shadow().draws()) receipt.put("shadowModels", Map.of("status", "NOT RUN", "reason", "The pack draws no shadows"));
        else if (SHADOW_MODELS) {
            require(configuration.draws(FeatureProgram.ENTITIES) && (observer.matchedCamera() || !observer.enabled()),
                    "Model caster proof needs the live staged models and matched camera");
            receipt.put("shadowModels", shadow.recordResidentFrameWithModels(memory, programs.shadow(), geometry,
                    inputs.shadowUniforms(), frame, inputs.terrain().blockEntities(), targets, observer.enabled() && ordinal == 0));
            if (light != null) receipt.put("shadowComputeLineage", light.connectedImages());
        } else shadow.recordResidentFrame(memory, programs.shadow(), geometry, inputs.shadowUniforms());
        timer.mark("shadow");
        if (light == null) return;
        // The camera's own values come first: the scene repeats some of them for its passes.
        var cameraValues = inputs.camera().valuesFor(frame);
        var sceneValues = inputs.sceneUniforms().get(Layer.SOLID);
        var values = new LinkedHashMap<String, UniformBlockWriter.Value>();
        for (String name : programs.shadowCompute().uniformNames()) {
            var value = cameraValues.containsKey(name) ? cameraValues.get(name) : sceneValues.get(name);
            if (value == null) throw LiveFrameUniforms.missing(name, "the light pass");
            values.put(name, value);
        }
        light.recordConnectedFrame(memory, programs.shadowCompute(), PackShadowComputeProgram.encodeValues(programs.shadowCompute(), values));
        timer.mark("shadowcomp");
        if (!observer.matchedCamera()) return;
        observer.note("matchedCamera", true);
        for (String name : NativePackShadowRaster.ATTACHMENTS)
            targets.captureHistory((VulkanGpuTexture) shadow.targets().texture(name, 0), 0, name);
        var storage = shadow.storage();
        var box = new NativeStorageImages.Box(176, 78, 181, 32, 32, 32);
        for (String name : List.of("voxel_img", "floodfill_img", "floodfill_img_copy"))
            targets.captureShadowVolume(storage.imageOwner(), storage.imagesByName().get(name), box, name);
    }

    static List<RenderSection> mainViewSections(LevelRenderer renderer, MinecraftFrameInputs.Snapshot frame) {
        List<RenderSection> visible = renderer.visibleSections();
        if (!CYLINDRICAL_SECTION_CULL) return visible;
        double radius = Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0;
        var kept = new ArrayList<RenderSection>(visible.size());
        for (var section : visible) {
            var origin = section.getRenderOrigin();
            // Bounds grown by one block on each side: fitted to the reference, which keeps sections at 256.9 and 257.3
            // blocks (unpadded nearest point) and drops those from 258.1 blocks.
            double dx = Math.max(origin.getX() - 1.0, Math.min(frame.cameraX(), origin.getX() + 17.0)) - frame.cameraX();
            double dz = Math.max(origin.getZ() - 1.0, Math.min(frame.cameraZ(), origin.getZ() + 17.0)) - frame.cameraZ();
            if (dx * dx + dz * dz <= radius * radius) kept.add(section);
        }
        return kept;
    }

    private static Object waterRoster(LevelRenderer renderer, MinecraftFrameInputs.Snapshot frame) {
        var visible = new HashSet<Long>();
        renderer.visibleSections().forEach(section -> visible.add(section.getSectionNode()));
        var client = Minecraft.getInstance();
        return TranslucentRosterSnapshot.capture(client.level, frame.cameraX(), frame.cameraZ(),
                client.options.getEffectiveRenderDistance(), (x, y, z) -> {
                    var origin = new BlockPos(x * 16, y * 16, z * 16);
                    var section = renderer.viewArea().getRenderSectionAt(origin);
                    if (section == null || !section.getRenderOrigin().equals(origin)) return 0;
                    int state = TranslucentRosterSnapshot.TRACKED;
                    if (visible.contains(section.getSectionNode())) state |= TranslucentRosterSnapshot.VISIBLE;
                    if (section.getSectionMesh() instanceof CompiledSectionMesh mesh) {
                        state |= TranslucentRosterSnapshot.BUILT;
                        if (mesh.getSectionDraw(ChunkSectionLayer.TRANSLUCENT) != null)
                            state |= TranslucentRosterSnapshot.TRANSLUCENT;
                    }
                    return state;
                });
    }

    /** First-frame evidence: the schedule, physical resources, compiled modules and where each input comes from. */
    private void describe(MinecraftFrameInputs.Snapshot frame, Map<String, UniformBlockWriter.Value> solid) throws IOException {
        var targets = screen.targets;
        var schedule = screen.schedule;
        for (var stage : schedule.stages()) stageStatus.put(stage.name(), "NOT RUN");
        if (!observer.enabled()) return;
        observer.note("persistentTargetLogicalBytes", targets.bytes());
        observer.note("persistentStageStatus", stageStatus);
        observer.note("persistentVerifiedOrder", List.copyOf(stageStatus.keySet()));
        observer.note("historyPublicationSchema", 1);
        observer.note("historyPublicationSchedule", schedule.publishHistory());
        var storage = new LinkedHashMap<String, String>();
        if (shadow.storage() != null) shadow.storage().imagesByName().forEach((name, image) -> storage.put(name, Long.toUnsignedString(image.imageHandle(), 16)));
        if (shadow.storage() != null) shadow.storage().buffersByBinding().forEach((binding, buffer) -> storage.put("bufferObject." + binding,
                Long.toUnsignedString(shadow.storage().bufferDescriptor(binding).buffer(), 16)));
        observer.note("physicalStorage", storage);
        observer.note("shadowStorageWriters", shadow.reflectedStorageWriters());
        var inventory = new LinkedHashMap<String, Object>();
        for (var entry : configuration.fullscreen().entrySet()) {
            var compiled = entry.getValue();
            observer.module(entry.getKey() + ".vert", compiled.vertex().module().spirv());
            observer.module(entry.getKey() + ".frag", compiled.fragment().module().spirv());
            var bindings = NativeGraphicsBindings.compile(compiled.contract(), compiled.vertex().usage(), compiled.fragment().usage(),
                    limits, UniformLayout.OPTIMIZED_SUBSET);
            inventory.put(entry.getKey(), Map.of("inputs", bindings.descriptors().stream()
                            .filter(input -> input.kind() != NativeGraphicsBindings.Kind.UNIFORM_BUFFER).map(NativeGraphicsBindings.Descriptor::name).toList(),
                    "uniformNamesAbsentFromTerrainProvider", bindings.requiredUniforms().members().stream()
                            .filter(member -> member.initialComponents().isEmpty() && !solid.containsKey(member.name()))
                            .map(member -> member.name()).toList()));
        }
        observer.note("fullscreenInputInventory", inventory);
        if (programs.shadow().draws()) {
            observer.module("shadow.vert", programs.shadow().vertex().module().spirv());
            observer.module("shadow.frag", programs.shadow().fragment().module().spirv());
        }
        if (light != null) observer.module("shadowcomp.comp", programs.shadowCompute().spirv());
        observer.module("terrain.vert", configuration.terrain().vertex().module().spirv());
        observer.module("terrain.frag", configuration.terrain().fragment().module().spirv());
        if (configuration.water() != null) {
            observer.module("terrain_water.vert", configuration.water().vertex().module().spirv());
            observer.module("terrain_water.frag", configuration.water().fragment().module().spirv());
        }
        observer.note("backend", com.mojang.blaze3d.systems.RenderSystem.getDevice().getDeviceInfo().backendName());
        observer.note("settingsSha256", configuration.settingsHash());
        observer.note("shaderTreeSha256", configuration.treeHash());
        observer.note("camera", List.of(frame.cameraX(), frame.cameraY(), frame.cameraZ()));
    }

    /** Retires every pass and target; safe after a partly recorded first frame. */
    @Override public void close() {
        if (closed) return;
        closed = true;
        var owned = new ArrayList<AutoCloseable>();
        owned.add(this::releaseScreen);
        owned.add(this::dropFar);
        if (sections != null) owned.add(sections);
        owned.add(observer);
        owned.add(this::retireLight);
        owned.add(shadow);
        owned.add(memory);
        ScreenPasses.closeAll(owned, "Could not retire the native Overworld renderer");
    }

    /** True once the game has finished every submission that used this renderer and its objects are destroyed. */
    boolean retired() {
        return closed && (light == null || light.destroyed()) && shadow.destroyed() && replaced.stream().allMatch(ScreenPasses::retired);
    }

    boolean cleanupSucceeded() { return (light == null || light.errors().isEmpty()) && (shadow.storage() == null || shadow.storage().cleanupErrors().isEmpty()); }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalStateException(message);
    }
}
