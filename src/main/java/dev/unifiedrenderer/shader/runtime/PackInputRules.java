package dev.unifiedrenderer.shader.runtime;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** What a sampler name stands for in a pack program. One table for every pass, by the rules of Iris. */
public final class PackInputRules {
    /** The passes that share one set of {@code texture.<group>.<sampler>} overrides. */
    public enum Group {
        GBUFFERS("gbuffers"), PREPARE("prepare"), DEFERRED("deferred"), COMPOSITE("composite");

        private final String prefix;
        Group(String prefix) { this.prefix = "texture." + prefix + "."; }

        /** The group of a fullscreen pass; the final pass belongs to the composites. */
        public static Group of(String pass) {
            return pass.startsWith("prepare") ? PREPARE : pass.startsWith("deferred") ? DEFERRED : COMPOSITE;
        }
    }

    public sealed interface Source {
        /** An image of the pack, or of the game when {@code path} has a namespace. */
        record Image(String path) implements Source {}
        record Target(int index) implements Source {}
        record SceneDepth(int index) implements Source {}
        record ShadowDepth(int index) implements Source {}
        record ShadowColor(int index) implements Source {}
        /** The eased depth in the middle of the screen, see {@link #centerDepthAsImage}. */
        record CenterDepth() implements Source {}
        /** The game's own table from block light and sky light to a color. */
        record LightTable() implements Source {}
        /** The custom image {@code image}, sampled. */
        record Storage(String image) implements Source {}
    }

    private static final String CENTER_DEPTH = "centerDepthSmooth", CENTER_DEPTH_IMAGE = "iris_centerDepthSmooth";
    private static final Pattern CENTER_DEPTH_DECLARATION = Pattern.compile("\\buniform\\s+float\\s+" + CENTER_DEPTH + "\\s*;");
    private static final List<String> SCENE_DEPTH = List.of("depthtex0", "depthtex1", "depthtex2");

    private PackInputRules() {}

    /** The eased center depth only exists on the GPU, so a pass that declares it as a number reads it from an image instead. */
    /** Whether a compiled stage reads the eased depth. */
    public static boolean readsCenterDepth(dev.unifiedrenderer.compiler.ShaderResourceUsage.Analysis usage) {
        return usage.active().stream().anyMatch(resource -> resource.declaration().name().equals(CENTER_DEPTH_IMAGE));
    }

    public static String centerDepthAsImage(String source) {
        var declaration = CENTER_DEPTH_DECLARATION.matcher(source);
        if (!declaration.find()) return source;
        return declaration.replaceAll("uniform sampler2D " + CENTER_DEPTH_IMAGE + ";")
                .replaceAll("\\b" + CENTER_DEPTH + "\\b", "texture(" + CENTER_DEPTH_IMAGE + ", vec2(0.5)).r");
    }

    /**
     * @param samplers all samplers of the program: {@code watershadow} changes what the other shadow names mean
     * @param textures see {@link PackFramePlan#textures}
     * @param storage  the custom images by the sampler that reads them
     * @return empty for a name the draw itself has to bind, such as the texture of a model
     */
    public static Optional<Source> source(String sampler, Set<String> samplers, Group group,
                                          Map<String, String> textures, Map<String, String> storage) {
        String image = textures.get(group.prefix + sampler);
        if (image == null && sampler.equals("noisetex")) image = textures.get("texture.noise");
        if (image != null) return Optional.of(new Source.Image(image));
        var target = PackRuntimePlan.colorIndex(sampler);
        if (target.isPresent()) return Optional.of(new Source.Target(target.getAsInt()));
        int depth = sampler.equals("gdepthtex") ? 0 : SCENE_DEPTH.indexOf(sampler);
        if (depth >= 0) return Optional.of(new Source.SceneDepth(depth));
        if (sampler.equals(CENTER_DEPTH_IMAGE)) return Optional.of(new Source.CenterDepth());
        boolean water = samplers.contains("watershadow");
        switch (sampler) {
            case "shadowtex0", "watershadow" -> { return Optional.of(new Source.ShadowDepth(0)); }
            case "shadowtex1" -> { return Optional.of(new Source.ShadowDepth(1)); }
            case "shadow" -> { return Optional.of(new Source.ShadowDepth(water ? 1 : 0)); }
            case "shadowcolor", "shadowcolor0" -> { return Optional.of(new Source.ShadowColor(0)); }
            case "shadowcolor1" -> { return Optional.of(new Source.ShadowColor(1)); }
            default -> { }
        }
        image = textures.get("customTexture." + sampler);
        if (image != null) return Optional.of(new Source.Image(image));
        image = storage.get(sampler);
        if (image != null) return Optional.of(new Source.Storage(image));
        if (group == Group.GBUFFERS && sampler.equals("lightmap")) return Optional.of(new Source.LightTable());
        // OpenGL leaves the sampler on unit zero, where a fullscreen pass has its first color target.
        return group == Group.GBUFFERS ? Optional.empty() : Optional.of(new Source.Target(0));
    }
}
