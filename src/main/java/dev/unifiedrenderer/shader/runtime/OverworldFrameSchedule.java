package dev.unifiedrenderer.shader.runtime;

import dev.unifiedrenderer.rendergraph.RenderGraphPlan.HistoryPolicy;
import dev.unifiedrenderer.rendergraph.RenderGraphPlan.ResourceSpec;
import dev.unifiedrenderer.shader.ShaderProgramPlan.Family;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * The order of a frame and the image every stage finds behind each color target. Iris keeps two images per target; a
 * fullscreen pass reads the current one and writes the other, which then becomes current. Scene draws use the current one.
 */
public final class OverworldFrameSchedule {
    private static final Set<String> EXECUTOR_REQUIREMENTS = Set.of("MIPMAP_GENERATION", "STORAGE_RESOURCE",
            "TEMPORAL_BOUNDARY", "UNSUPPORTED_FORMAT");

    public static final String PREPARE = "prepare", SKY = "sky", TERRAIN_SOLID = "terrain_solid",
            TERRAIN_CUTOUT = "terrain_cutout", MODELS = "opaque_blocks", HAND = "hand_solid", TRANSLUCENT_MODELS = "special_translucent",
            WATER = "terrain_water", AFTER_TERRAIN = "after_terrain", CLOUDS = "clouds", WEATHER = "weather", WORLD_BORDER = "world_border",
            SEE_THROUGH = "see_through_text", HAND_WATER = "hand_water", FINAL = "final";
    /** Copies the scene depth into {@code depthtex2} (Iris's no-hand depth) immediately before the solid hand. */
    public static final String DEPTH_PRE_HAND = "depth_prehand";
    /** Copies the scene depth into {@code depthtex1} (Iris's no-translucents depth) after the hand, before the deferred passes. */
    public static final String DEPTH_OPAQUE = "depth_opaque";

    /**
     * Scene stages before the deferred passes. The particle batches follow the game's hash order. Both depth copies run
     * whether or not a hand was submitted, so neither snapshot can outlive its frame (iris-hand-r6, iris-empty-hand-r1).
     */
    public static final List<String> OPAQUE_SCENE = List.of(SKY, TERRAIN_SOLID, TERRAIN_CUTOUT, MODELS, "particles", "particles_items",
            "particles_terrain", DEPTH_PRE_HAND, HAND, DEPTH_OPAQUE);
    /**
     * Scene stages after them, in the order Iris draws them (iris-det-x2). The game submits the outlines of translucent
     * blocks after its particles, both after the terrain.
     */
    public static final List<String> TRANSLUCENT_SCENE = List.of(TRANSLUCENT_MODELS, WATER, "particles_translucent_items",
            "particles_translucent_terrain", "particles_translucent", AFTER_TERRAIN, CLOUDS, WEATHER, WORLD_BORDER, SEE_THROUGH, HAND_WATER);

    public record ColorSide(int target, boolean alternate) {
        public String id() { return "colortex" + target; }
        public int side() { return alternate ? 1 : 0; }
    }

    /**
     * @param alternates targets whose alternate image is current while the stage runs
     * @param writes attachments of a fullscreen pass; a scene draw attaches the current images of its program's targets
     * @param mipSources images that get new mips right before the stage
     * @param mipped images whose mips are sampled: from their first generation until the end of the frame, whatever is drawn in between
     */
    public record Stage(String name, Set<Integer> alternates, List<ColorSide> writes, List<ColorSide> mipSources,
                        Set<ColorSide> mipped, boolean writesFinal, PackRuntimePlan.Viewport viewport) {
        public Stage(String name, Set<Integer> alternates, List<ColorSide> writes, List<ColorSide> mipSources, Set<ColorSide> mipped, boolean writesFinal) {
            this(name, alternates, writes, mipSources, mipped, writesFinal, PackRuntimePlan.Viewport.FULL);
        }
        public Stage {
            alternates = Set.copyOf(alternates);
            writes = List.copyOf(writes);
            mipSources = List.copyOf(mipSources);
            mipped = Set.copyOf(mipped);
        }
        public ColorSide current(int target) { return new ColorSide(target, alternates.contains(target)); }
    }

    public record Publication(ColorSide source, ColorSide destination) {}

    public record Frame(List<ResourceSpec> images, List<Stage> stages, List<Publication> publishHistory,
                        List<PackRuntimePlan.Buffer> initialization, Set<Integer> absentTargets) {
        public Frame {
            images = List.copyOf(images);
            stages = List.copyOf(stages);
            publishHistory = List.copyOf(publishHistory);
            initialization = List.copyOf(initialization);
            absentTargets = Set.copyOf(absentTargets);
        }
        public boolean has(String stage) { return stages.stream().anyMatch(candidate -> candidate.name().equals(stage)); }
    }

    private OverworldFrameSchedule() {}

    /**
     * @param allocated targets that any program draws or samples; the pack may declare more
     * @param enabled the prepare pass and the scene stages that something draws in
     */
    public static Frame compile(PackRuntimePlan.Plan plan, Set<Integer> allocated, Set<String> enabled) {
        var issue = plan.issues().stream().filter(value -> !EXECUTOR_REQUIREMENTS.contains(value.code())).findFirst();
        require(issue.isEmpty(), "The pack's frame has an unresolved source issue: " + issue.orElse(null));
        require(!plan.passes().isEmpty() && plan.passes().getLast().family() == Family.FINAL, "The pack's frame ends without a final pass");
        var known = new TreeSet<>(List.of(PREPARE));
        known.addAll(OPAQUE_SCENE);
        known.addAll(TRANSLUCENT_SCENE);
        require(known.containsAll(enabled), "Unknown stage among " + enabled);
        var active = new TreeSet<>(allocated);
        require(plan.buffers().keySet().containsAll(active), "Targets " + active + " differ from the plan's " + plan.buffers().keySet());
        var absent = new TreeSet<>(plan.buffers().keySet());
        absent.removeAll(active);
        var images = new ArrayList<ResourceSpec>();
        var initialization = new ArrayList<PackRuntimePlan.Buffer>();
        for (int target : active) {
            var buffer = plan.buffers().get(target);
            var format = buffer.format().orElseThrow(() ->
                    new IllegalArgumentException("Allocated target needs an exact native format: " + buffer.id()));
            images.add(new ResourceSpec(buffer.id(), format, buffer.width(), buffer.height(),
                    buffer.mipLevels(), HistoryPolicy.HISTORY));
            initialization.add(buffer);
        }
        images.add(new ResourceSpec("packFinal", plan.finalFormat(), plan.width(), plan.height(), 1, HistoryPolicy.TRANSIENT));

        var alternates = new TreeSet<Integer>();
        var mipped = new java.util.HashSet<ColorSide>();
        var stages = new ArrayList<Stage>();
        if (enabled.contains(PREPARE)) {
            // It writes custom images only, but Iris attaches its default target like that of any fullscreen pass and flips it.
            stages.add(new Stage(PREPARE, alternates, List.of(new ColorSide(0, !alternates.contains(0))), List.of(), mipped, false));
            flip(active, alternates, 0);
        }
        for (String name : OPAQUE_SCENE) scene(stages, enabled, name, alternates, mipped);
        boolean translucent = false;
        for (var pass : plan.passes()) {
            if (!translucent && pass.family() != Family.DEFERRED) {
                translucent = true;
                for (String name : TRANSLUCENT_SCENE) scene(stages, enabled, name, alternates, mipped);
            }
            boolean isFinal = pass.family() == Family.FINAL;
            var mips = new ArrayList<ColorSide>();
            for (int target : pass.mipmapsBefore()) {
                require(active.contains(target) && plan.buffers().get(target).mipLevels() > 1,
                        "Mip action needs an allocated chain: " + pass.id() + "/colortex" + target);
                mips.add(new ColorSide(target, alternates.contains(target)));
            }
            mipped.addAll(mips);
            var writes = new ArrayList<ColorSide>();
            if (!isFinal) for (int target : pass.outputs()) {
                require(active.contains(target), "Draw uses an absent target: " + pass.id() + "/colortex" + target);
                writes.add(new ColorSide(target, !alternates.contains(target)));
            }
            stages.add(new Stage(pass.id(), alternates, writes, mips, mipped, isFinal, pass.viewport()));
            for (int target : pass.implicitWrittenFlips()) flip(active, alternates, target);
            for (int target : pass.additionalTrueFlips()) flip(active, alternates, target);
        }
        var publication = new ArrayList<Publication>();
        for (var buffer : initialization)
            if (buffer.temporal() && alternates.contains(buffer.index()))
                publication.add(new Publication(new ColorSide(buffer.index(), true), new ColorSide(buffer.index(), false)));
        return new Frame(images, stages, publication, initialization, absent);
    }

    private static void scene(List<Stage> stages, Set<String> enabled, String name, Set<Integer> alternates, Set<ColorSide> mipped) {
        if (enabled.contains(name)) stages.add(new Stage(name, alternates, List.of(), List.of(), mipped, false));
    }

    private static void flip(Set<Integer> active, Set<Integer> alternates, int target) {
        require(active.contains(target), "Cannot flip unallocated colortex" + target);
        if (!alternates.add(target)) alternates.remove(target);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
