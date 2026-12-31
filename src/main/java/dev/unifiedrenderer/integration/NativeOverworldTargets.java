package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Gpu;
import dev.unifiedrenderer.game.Pipelines;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.compiler.ShaderResourceUsage;
import dev.unifiedrenderer.compiler.SpirvReflection;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.ColorClear;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.HistoryPolicy;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.ResourceSpec;
import dev.unifiedrenderer.integration.scene.FeatureRoutes;
import dev.unifiedrenderer.shader.runtime.FeatureProgram;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule;
import dev.unifiedrenderer.shader.runtime.OverworldFrameSchedule.ColorSide;
import dev.unifiedrenderer.shader.runtime.PackDimension;
import dev.unifiedrenderer.shader.runtime.PackCloudProgram;
import dev.unifiedrenderer.shader.runtime.PackFramePlan;
import dev.unifiedrenderer.shader.runtime.PackFullscreenProgram;
import dev.unifiedrenderer.shader.runtime.PackInputRules;
import dev.unifiedrenderer.shader.runtime.PackPrepareProgram;
import dev.unifiedrenderer.shader.runtime.PackSource;
import dev.unifiedrenderer.shader.runtime.PackRuntimePlan;
import dev.unifiedrenderer.shader.runtime.PackShadowTargetPlan;
import dev.unifiedrenderer.shader.runtime.PackTerrainSceneProgram;
import dev.unifiedrenderer.shader.runtime.PackOverworldSkyProgram;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkClearColorValue;
import org.lwjgl.vulkan.VkImageCopy;
import org.lwjgl.vulkan.VkImageSubresourceRange;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.lwjgl.vulkan.VK10.*;

/**
 * The pack's color and depth images at the size of the window, two per color target as in Iris, and their history. Every
 * image has its rows bottom-up like in OpenGL, also the game's own, so passes draw into and sample them as they are.
 */
final class NativeOverworldTargets implements AutoCloseable {
    static final boolean OUTLINE = Boolean.getBoolean("unifiedrenderer.persistentOverworldOutline");
    private static final String OUTLINED = "outlinedFinal";
    private static final List<String> DEPTH = List.of("depthtex0", "depthtex1", "depthtex2");
    private static final String WATER_MASK = "waterMask";
    private static final long BUDGET = 2L << 30;
    /**
     * {@code sizing} gives {@code schedule} for another window. The programs of the scene are null where nothing draws with them,
     * and {@code cutout} where {@code terrain} is for all opaque terrain.
     */
    record Configuration(OverworldFrameSchedule.Frame schedule, Sizing sizing, PackShadowTargetPlan shadowTargets, String treeHash, String settingsHash,
                         Map<String, PackFullscreenProgram.Compiled> fullscreen,
                         PackTerrainSceneProgram.Compiled terrain, PackTerrainSceneProgram.Compiled cutout, PackTerrainSceneProgram.Compiled water,
                         PackOverworldSkyProgram.Compiled sky, Map<FeatureProgram, PackTerrainSceneProgram.Compiled> features,
                         PackTerrainSceneProgram.Compiled weather, PackTerrainSceneProgram.Compiled particles,
                         PackCloudProgram.Compiled clouds) {
        boolean draws(FeatureProgram program) { return features.containsKey(program); }
        /** The material maps that any scene program samples. */
        Set<MaterialTextures.Kind> materials() {
            return Stream.concat(features.values().stream(), Stream.of(terrain, cutout, water, weather, particles)).filter(Objects::nonNull)
                    .flatMap(program -> Stream.of(program.vertex(), program.fragment())).flatMap(stage -> stage.usage().active().stream())
                    .flatMap(resource -> MaterialTextures.Kind.of(resource.declaration().name()).stream()).collect(Collectors.toUnmodifiableSet());
        }
        boolean readsCenterDepth() {
            return fullscreen.values().stream().flatMap(program -> Stream.of(program.vertex(), program.fragment()))
                    .anyMatch(stage -> PackInputRules.readsCenterDepth(stage.usage()));
        }
    }

    interface Sizing { OverworldFrameSchedule.Frame at(int width, int height); }

    static Configuration compile(PackFramePlan frame, PackSource source) throws IOException {
        try (var work = new ProgramWork(Map.of(), () -> {})) { return compile(work.piece("frame", () -> frame), source, work); }
    }

    /** Compiles every program the frame needs, side by side. */
    static Configuration compile(CompletableFuture<PackFramePlan> planned, PackSource source, ProgramWork work) throws IOException {
        boolean precipitation = RenderMode.feature("unifiedrenderer.persistentOverworldWeather");
        // The Nether has no sky: neither the game nor Iris draws one there.
        var skyWork = source.dimension() != PackDimension.NETHER && RenderMode.feature("unifiedrenderer.persistentOverworldSky")
                ? work.piece("sky", () -> PackOverworldSkyProgram.compile(source)) : null;
        var terrainWork = work.piece("terrain", () -> PackTerrainSceneProgram.compileResident(source));
        var cutoutWork = work.piece("cutout", () -> PackTerrainSceneProgram.compileCutout(source));
        var waterWork = RenderMode.feature("unifiedrenderer.persistentOverworldWater") ? work.piece("water", () -> PackTerrainSceneProgram.compileWater(source)) : null;
        var featureWork = new EnumMap<FeatureProgram, CompletableFuture<PackTerrainSceneProgram.Compiled>>(FeatureProgram.class);
        for (var id : FeatureRoutes.enabled()) featureWork.put(id, work.piece("feature " + id, () -> PackTerrainSceneProgram.compileFeature(source, id)));
        var weatherWork = precipitation ? work.piece("weather", () -> PackTerrainSceneProgram.compileWeather(source)) : null;
        // Only the Overworld has clouds.
        var cloudWork = source.dimension() == PackDimension.OVERWORLD && precipitation ? work.piece("clouds", () -> PackTerrainSceneProgram.compileClouds(source)) : null;
        var particleWork = RenderMode.feature("unifiedrenderer.persistentOverworldParticles") ? work.piece("particles", () -> PackTerrainSceneProgram.compileParticles(source)) : null;
        var prepareWork = work.piece("pass prepare", () -> PackFullscreenProgram.find(source, OverworldFrameSchedule.PREPARE, true));
        var frame = ProgramWork.get(planned);
        var plan = frame.targets();
        var passWork = new LinkedHashMap<String, CompletableFuture<PackFullscreenProgram.Compiled>>();
        for (var pass : plan.passes()) passWork.put(pass.id(), work.piece("pass/" + pass.id(), () -> PackFullscreenProgram.compile(source, pass.id(), true)));
        String tree = frame.shaderTreeSha256(), options = frame.settingsSha256();
        java.util.function.BiConsumer<String, String> unchanged = (programTree, programOptions) -> {
            if (!tree.equals(programTree) || !options.equals(programOptions))
                throw new IllegalArgumentException("The pack or its options changed while its programs compiled");
        };
        // A target that no program draws or samples is never created.
        var allocated = new TreeSet<Integer>();
        var enabled = new TreeSet<>(List.of(OverworldFrameSchedule.TERRAIN_SOLID, OverworldFrameSchedule.TERRAIN_CUTOUT,
                OverworldFrameSchedule.DEPTH_OPAQUE));
        var programs = new LinkedHashMap<String, PackFullscreenProgram.Compiled>();
        for (var pass : plan.passes()) {
            var program = ProgramWork.get(passWork.get(pass.id()));
            unchanged.accept(program.treeHash(), program.settingsHash());
            programs.put(pass.id(), program);
            allocated.addAll(pass.outputs());
        }
        ProgramWork.get(prepareWork).ifPresent(program -> {
            unchanged.accept(program.treeHash(), program.settingsHash());
            programs.put(OverworldFrameSchedule.PREPARE, program);
            enabled.add(OverworldFrameSchedule.PREPARE);
            allocated.add(0);
        });
        programs.forEach((name, program) -> allocated.addAll(reads(frame, PackInputRules.Group.of(name), program.vertex(), program.fragment())));

        var scene = new ArrayList<PackTerrainSceneProgram.Compiled>();
        var terrain = ProgramWork.get(terrainWork);
        scene.add(terrain);
        var cutout = ProgramWork.get(cutoutWork).orElse(null);
        if (cutout != null) scene.add(cutout);
        PackTerrainSceneProgram.Compiled water = null, weather = null, particles = null;
        if (waterWork != null) {
            scene.add(water = ProgramWork.get(waterWork));
            enabled.add(OverworldFrameSchedule.WATER);
        }
        PackOverworldSkyProgram.Compiled sky = null;
        if (skyWork != null) {
            sky = ProgramWork.get(skyWork);
            unchanged.accept(sky.tree(), sky.settings());
            for (var program : List.of(sky.basic(), sky.textured())) {
                allocated.addAll(program.targets());
                allocated.addAll(reads(frame, PackInputRules.Group.GBUFFERS, program.vertex(), program.fragment()));
            }
            enabled.add(OverworldFrameSchedule.SKY);
        }
        var features = new EnumMap<FeatureProgram, PackTerrainSceneProgram.Compiled>(FeatureProgram.class);
        for (var entry : featureWork.entrySet()) {
            var program = ProgramWork.get(entry.getValue());
            features.put(entry.getKey(), program);
            scene.add(program);
        }
        if (features.containsKey(FeatureProgram.BLOCK)) enabled.add(OverworldFrameSchedule.MODELS);
        if (features.containsKey(FeatureProgram.BEACON)) enabled.add(OverworldFrameSchedule.TRANSLUCENT_MODELS);
        if (features.containsKey(FeatureProgram.LINE)) enabled.add(OverworldFrameSchedule.AFTER_TERRAIN);
        if (features.containsKey(FeatureProgram.BLOCK_TRANSLUCENT)) enabled.add(OverworldFrameSchedule.SEE_THROUGH);
        if (features.containsKey(FeatureProgram.HAND)) enabled.addAll(List.of(OverworldFrameSchedule.DEPTH_PRE_HAND, OverworldFrameSchedule.HAND));
        if (features.containsKey(FeatureProgram.HAND_WATER)) enabled.add(OverworldFrameSchedule.HAND_WATER);
        if (weatherWork != null) {
            scene.add(weather = ProgramWork.get(weatherWork));
            enabled.add(OverworldFrameSchedule.WEATHER);
        }
        var clouds = cloudWork == null ? null : ProgramWork.get(cloudWork).orElse(null);
        if (clouds != null) {
            scene.add(clouds.program());
            enabled.add(OverworldFrameSchedule.CLOUDS);
        }
        if (particleWork != null) {
            scene.add(particles = ProgramWork.get(particleWork));
            for (var route : NativePackParticles.Route.values()) if (route.enabled()) enabled.add(route.stage);
        }
        for (var program : scene) {
            unchanged.accept(program.shaderTree(), program.settingsHash());
            allocated.addAll(program.targets());
            allocated.addAll(reads(frame, PackInputRules.Group.GBUFFERS, program.vertex(), program.fragment()));
        }
        java.util.function.Function<PackRuntimePlan.Plan, OverworldFrameSchedule.Frame> schedule =
                sized -> OverworldFrameSchedule.compile(sized, allocated, enabled);
        return new Configuration(schedule.apply(plan), (width, height) -> schedule.apply(frame.sizing().at(width, height)),
                frame.shadow(), tree, options, Map.copyOf(programs), terrain, cutout, water, sky, Collections.unmodifiableMap(features), weather, particles, clouds);
    }

    /** The color targets a program samples. */
    private static Set<Integer> reads(PackFramePlan frame, PackInputRules.Group group, PackPrepareProgram.Stage vertex, PackPrepareProgram.Stage fragment) {
        var names = Stream.concat(vertex.usage().active().stream(), fragment.usage().active().stream()).map(ShaderResourceUsage.Resource::declaration)
                .filter(value -> value.kind() == SpirvReflection.Kind.SAMPLED_IMAGE).map(SpirvReflection.Resource::name).collect(Collectors.toSet());
        var targets = new TreeSet<Integer>();
        for (String name : names)
            if (PackInputRules.source(name, names, group, frame.textures(), Map.of()).orElse(null) instanceof PackInputRules.Source.Target target)
                targets.add(target.index());
        return targets;
    }

    private final GameFrameResources resources;
    private final VulkanCommandEncoder encoder;
    /** Only when the screen is not sRGB. */
    private NativeImageDraw conversion;
    private NativeSamplers samplers;
    private final OverworldFrameSchedule.Frame schedule;
    private final Set<Integer> opaque;
    private final Map<String, OverworldFrameSchedule.Stage> stages;
    final FrameObserver observer;
    private final boolean outline;
    private long historyFrame;
    private Long publishedFrame;
    private final boolean waterMask;
    /** Whether something was drawn into the mask since it was last emptied. */
    private boolean waterMasked = true;
    private boolean initialized;
    private boolean retired;

    NativeOverworldTargets(OverworldFrameSchedule.Frame schedule, int width, int height, FrameObserver observer) {
        this.schedule = schedule;
        opaque = schedule.initialization().stream().filter(PackRuntimePlan.Buffer::opaque).map(PackRuntimePlan.Buffer::index)
                .collect(Collectors.toUnmodifiableSet());
        stages = schedule.stages().stream().collect(Collectors.toUnmodifiableMap(OverworldFrameSchedule.Stage::name, stage -> stage));
        this.observer = observer;
        // Vanilla blends its outline over a presented frame; only a capture keeps a composite of its own.
        outline = OUTLINE && observer.enabled();
        var images = new ArrayList<>(schedule.images());
        var destination = images.stream().filter(spec -> spec.id().equals("packFinal")).findFirst().orElseThrow();
        if (destination.width() != width || destination.height() != height)
            throw new IllegalArgumentException("Live viewport differs from the measured Overworld target allocation");
        for (String name : DEPTH)
            images.add(new ResourceSpec(name, GpuFormat.D32_FLOAT, width, height, 1, HistoryPolicy.TRANSIENT));
        waterMask = Pipelines.WATER_MASK_APART && stages.containsKey(OverworldFrameSchedule.WATER);
        if (waterMask) images.add(new ResourceSpec(WATER_MASK, GpuFormat.D32_FLOAT, width, height, 1, HistoryPolicy.TRANSIENT));
        if (outline) images.add(new ResourceSpec(OUTLINED, destination.format(), width, height, 1, HistoryPolicy.TRANSIENT));
        encoder = RendererDiagnostics.borrowedVulkanDevice().createCommandEncoder();
        resources = new GameFrameResources(RenderSystem.getDevice(), images,
                new GameFrameResources.Limits(8192, BUDGET, 64, 2, BUDGET));
    }

    void beginFrame(ColorClear fog, long sequence) {
        // A frame the game drew itself leaves the kept images one or more frames old, as a slow frame does.
        if (initialized && (publishedFrame == null || publishedFrame != historyFrame || sequence <= historyFrame))
            throw new IllegalStateException("Previous Overworld history was not published");
        historyFrame = sequence;
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            var color = VkClearColorValue.calloc(stack);
            var range = VkImageSubresourceRange.calloc(1, stack);
            range.get(0).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            for (var buffer : schedule.initialization()) {
                if (initialized && !buffer.clearEveryFrame()) continue;
                ColorClear clear = buffer.clear().resolve(fog);
                color.float32(0, clear.r()).float32(1, clear.g()).float32(2, clear.b()).float32(3, clear.a());
                // OpenGL clears level zero only: old mips stay until the pack generates new ones.
                range.get(0).levelCount(initialized ? 1 : buffer.mipLevels());
                for (int side = 0; side < 2; side++)
                    vkCmdClearColorImage(commands, ((VulkanGpuTexture) resources.texture(buffer.id(), side)).vkImage(),
                            VK_IMAGE_LAYOUT_GENERAL, color, range);
            }
            if (!initialized) {
                range.get(0).levelCount(1);
                for (int channel = 0; channel < 4; channel++) color.float32(channel, 0);
                vkCmdClearColorImage(commands, ((VulkanGpuTexture) finalView().texture()).vkImage(),
                        VK_IMAGE_LAYOUT_GENERAL, color, range);
            }
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not record Overworld clears");
            encoder.execute(commands);
        }
        RenderSystem.getDevice().createCommandEncoder().clearDepthTexture(depth(), 0);
        if (waterMask && waterMasked) RenderSystem.getDevice().createCommandEncoder().clearDepthTexture(waterMaskView().texture(), 0);
        waterMasked = false;
        for (var copy : schedule.publishHistory())
            captureHistory(texture(copy.destination()), 0, copy.destination().id() + "-begin");
        initialized = true;
    }

    private VulkanGpuTexture texture(ColorSide side) {
        return (VulkanGpuTexture) resources.texture(side.id(), side.side());
    }

    /** Copies an image of the same size and format, texel by texel. */
    private void copyImage(VulkanGpuTexture source, VulkanGpuTexture destination) {
        if (source.vkImage() == destination.vkImage() || source.getFormat() != destination.getFormat()
                || source.getWidth(0) != destination.getWidth(0) || source.getHeight(0) != destination.getHeight(0))
            throw new IllegalStateException("Expected distinct images of one size and format: " + source.getFormat() + " " + source.getWidth(0) + "x"
                    + source.getHeight(0) + " and " + destination.getFormat() + " " + destination.getWidth(0) + "x" + destination.getHeight(0));
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            var regions = VkImageCopy.calloc(1, stack);
            int aspect = source.getFormat().hasColorAspect() ? VK_IMAGE_ASPECT_COLOR_BIT : VK_IMAGE_ASPECT_DEPTH_BIT;
            regions.get(0).srcSubresource().aspectMask(aspect).layerCount(1);
            regions.get(0).dstSubresource().aspectMask(aspect).layerCount(1);
            regions.get(0).extent().set(source.getWidth(0), source.getHeight(0), 1);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            vkCmdCopyImage(commands, source.vkImage(), VK_IMAGE_LAYOUT_GENERAL, destination.vkImage(), VK_IMAGE_LAYOUT_GENERAL, regions);
            VulkanCommandEncoder.memoryBarrier(commands, stack);
        }
        if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not copy an image");
        encoder.execute(commands);
    }

    /** Color images whose contents the next frame reads. */
    int keptColors() { return schedule.publishHistory().size(); }

    VulkanGpuTexture keptColor(int index) {
        return index < keptColors() ? texture(schedule.publishHistory().get(index).destination()) : null;
    }

    Map<String, Object> publishHistory() {
        if (!initialized || (publishedFrame != null && publishedFrame == historyFrame))
            throw new IllegalStateException("History publication must run once per initialized frame");
        var copies = new LinkedHashMap<String, Object>();
        for (var copy : schedule.publishHistory()) {
            var source = texture(copy.source());
            var destination = texture(copy.destination());
            if (source.vkImage() == destination.vkImage() || source.getFormat() != destination.getFormat()
                    || source.getWidth(0) != destination.getWidth(0) || source.getHeight(0) != destination.getHeight(0)
                    || source.getMipLevels() != destination.getMipLevels()
                    || (source.usage() & GpuTexture.USAGE_COPY_SRC) == 0
                    || (destination.usage() & GpuTexture.USAGE_COPY_DST) == 0)
                throw new IllegalStateException("Invalid history copy: " + copy);
            copies.put(copy.source().id(), Map.of("source", NativeOverworldFullscreen.id(source),
                    "destination", NativeOverworldFullscreen.id(destination), "format", source.getFormat(),
                    "width", source.getWidth(0), "height", source.getHeight(0), "level", 0, "layer", 0, "layers", 1));
            captureHistory(source, 0, copy.source().id() + "-before");
            captureTail(copy.source(), "before");
            captureTail(copy.destination(), "before");
        }
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            var regions = VkImageCopy.calloc(1, stack);
            var region = regions.get(0);
            region.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            region.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            for (var copy : schedule.publishHistory()) {
                var source = texture(copy.source());
                var destination = texture(copy.destination());
                region.extent().set(source.getWidth(0), source.getHeight(0), 1);
                vkCmdCopyImage(commands, source.vkImage(), VK_IMAGE_LAYOUT_GENERAL,
                        destination.vkImage(), VK_IMAGE_LAYOUT_GENERAL, regions);
            }
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not record Overworld history copies");
            encoder.execute(commands);
        }
        for (var copy : schedule.publishHistory()) {
            captureHistory(texture(copy.destination()), 0, copy.destination().id() + "-published");
            captureTail(copy.source(), "published");
            captureTail(copy.destination(), "published");
        }
        captureHistory((VulkanGpuTexture) finalView().texture(), 0, "packFinal-published");
        publishedFrame = historyFrame;
        return Map.of("after", "final", "sequence", historyFrame, "layout", "GENERAL",
                "order", schedule.publishHistory().stream().map(copy -> copy.source().id()).toList(), "copies", copies);
    }

    private void captureTail(ColorSide side, String boundary) {
        var image = texture(side);
        for (int level = 1; level < image.getMipLevels(); level++)
            captureHistory(image, level, side.id() + (side.alternate() ? "-alt-" : "-main-") + boundary);
    }

    void captureHistory(VulkanGpuTexture image, int level, String boundary) { observer.image(historyFrame, image, level, boundary); }

    void captureOpaqueVertexBuffer(VulkanGpuBuffer source, String boundary) { observer.buffer(historyFrame, source, boundary); }

    void captureShadowVolume(NativeStorageImages owner, NativeStorageImages.Image image, NativeStorageImages.Box box, String label) {
        observer.volume(historyFrame, owner, image, box, label);
    }

    OverworldFrameSchedule.Stage stage(String name) {
        var stage = stages.get(name);
        if (stage == null) throw new IllegalArgumentException("The frame has no stage " + name);
        return stage;
    }

    /** Level zero, to draw into or to sample without mips. */
    VulkanGpuTextureView view(ColorSide side) { return (VulkanGpuTextureView) resources.view(side.id(), side.side(), 0); }
    /** Whether programs read one as the alpha of this target. */
    boolean opaque(int target) { return opaque.contains(target); }
    /** The image with its mips. */
    VulkanGpuTextureView chain(ColorSide side) { return (VulkanGpuTextureView) resources.chainView(side.id(), side.side()); }
    /** The images that a scene program with these targets draws into during a stage. */
    List<VulkanGpuTextureView> attachments(OverworldFrameSchedule.Stage stage, List<Integer> targets) {
        return targets.stream().map(stage::current).map(this::view).toList();
    }

    /** Keeps the images of a scene stage as evidence. */
    void capture(String label, OverworldFrameSchedule.Stage stage, List<Integer> targets) {
        if (!observer.enabled()) return;
        captureHistory(depth(), 0, label + "-depth");
        for (int target : targets) captureHistory(texture(stage.current(target)), 0, label + "-colortex" + target);
    }
    // Minecraft processes its outline mask after the prepared translucent groups. Reuse its actual
    // post-chain output and blitter, keeping the pack output and temporal resources independent.
    String outlineMask(com.mojang.blaze3d.pipeline.RenderTarget target) {
        var mask = (VulkanGpuTexture) target.getColorTextureView().texture();
        requireOutlineExtent(mask);
        captureHistory(mask, 0, "outline-mask");
        return NativeOverworldFullscreen.id(mask);
    }

    private void requireOutlineExtent(VulkanGpuTexture mask) {
        if (!outline || mask.getWidth(0) != finalView().getWidth(0) || mask.getHeight(0) != finalView().getHeight(0)
                || mask.getFormat() != GpuFormat.RGBA8_UNORM)
            throw new IllegalStateException("Unsupported Minecraft entity outline extent or format " + mask.getFormat());
    }

    Map<String, Object> compositeOutline(com.mojang.blaze3d.pipeline.RenderTarget target, String maskId) {
        var filtered = (VulkanGpuTexture) target.getColorTextureView().texture();
        requireOutlineExtent(filtered);
        var result = (VulkanGpuTextureView) resources.view(OUTLINED, 0, 0);
        var color = (VulkanGpuTexture) result.texture();
        var source = (VulkanGpuTexture) finalView().texture();
        if (source == color || filtered == color || filtered == source || !NativeOverworldFullscreen.id(filtered).equals(maskId))
            throw new IllegalStateException("Entity outline target aliased or replaced");
        captureHistory(filtered, 0, "outline-filtered");
        copyImage(source, color);
        Gpu.blend(target, result, depthView());
        captureHistory(color, 0, "outline-result");
        captureHistory(depth(), 0, "outline-depth");
        return Map.of("status", "LIVE", "pipeline", "minecraft:entity_outline", "after", "historyPublication",
                "mask", maskId, "input", NativeOverworldFullscreen.id(source), 
                "result", NativeOverworldFullscreen.id(color), "depth", NativeOverworldFullscreen.id(depth()));
    }

    /**
     * Copies the finished image into the game's world color target. Exact texel copies, so no color transfer is applied.
     * Vanilla blends the entity outline over the target later in the frame. A test pattern, when given, replaces the image first.
     */
    Map<String, Object> present(VulkanGpuTexture destination, java.nio.ByteBuffer testPattern) {
        var packFinal = (VulkanGpuTexture) finalView().texture();
        if (testPattern != null) RenderSystem.getDevice().createCommandEncoder().writeToTexture(packFinal, testPattern,
                0, 0, 0, 0, packFinal.getWidth(0), packFinal.getHeight(0));
        copyImage(packFinal, destination);
        return Map.of("source", testPattern != null ? "testPattern" : "packFinal");
    }

    /** Turns the presented image into the colors of another screen. The finished frame's own image serves as the copy to read. */
    void convert(VulkanGpuTextureView screen, OutputColorSpace space) {
        if (conversion == null) {
            samplers = new NativeSamplers(RendererDiagnostics.borrowedVulkanDevice().vkDevice());
            conversion = new NativeImageDraw("screen-colors", space.fragment(), 1, samplers.get(false, false, false, 1), screen.texture().getFormat());
        }
        copyImage((VulkanGpuTexture) screen.texture(), (VulkanGpuTexture) finalView().texture());
        var commands = encoder.allocateAndBeginTransientCommandBuffer();
        try (var stack = MemoryStack.stackPush()) {
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            conversion.record(commands, stack, screen, 0, finalView());
            VulkanCommandEncoder.memoryBarrier(commands, stack);
            if (vkEndCommandBuffer(commands) != VK_SUCCESS) throw new IllegalStateException("Could not convert the screen's colors");
            encoder.execute(commands);
        }
    }

    VulkanGpuTextureView finalView() { return (VulkanGpuTextureView) resources.view("packFinal", 0, 0); }
    /** {@code depthtex0} is the scene's, {@code depthtex1} the one without translucents, {@code depthtex2} the one without the hand. */
    VulkanGpuTextureView depth(int index) { return (VulkanGpuTextureView) resources.view(DEPTH.get(index), 0, 0); }
    VulkanGpuTextureView depthView() { return depth(0); }
    VulkanGpuTexture depth() { return (VulkanGpuTexture) depth(0).texture(); }

    /** The depths that water must be in front of, such as those of the inside of a boat; null when they are part of the scene's. */
    VulkanGpuTextureView waterMaskView() { return waterMask ? (VulkanGpuTextureView) resources.view(WATER_MASK, 0, 0) : null; }
    /** Before something is drawn into the mask. */
    void maskWater() { waterMasked = true; }

    /** Copies the depth of the finished frame into the game's own. */
    void presentDepth(VulkanGpuTexture destination) { copyImage(depth(), destination); }

    void publishOpaqueDepth() { copyImage(depth(), (VulkanGpuTexture) depth(1).texture()); }

    /** Runs in every frame with a hand pass, whether or not a hand is drawn. */
    void publishHandFreeDepth() { copyImage(depth(), (VulkanGpuTexture) depth(2).texture()); }

    long bytes() { return resources.activeLogicalBytes(); }

    @Override public void close() {
        if (resources.isClosed()) return;
        resources.close();
        encoder.queueForDestroy(() -> {
            if (conversion != null) {
                conversion.destroy();
                samplers.destroy();
            }
            retired = true;
        });
    }

    boolean retired() { return retired; }
}
