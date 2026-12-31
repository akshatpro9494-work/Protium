package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Textures;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.unifiedrenderer.compiler.UniformBlockWriter;
import net.minecraft.client.Minecraft;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Atlas dimensions from the last actual albedo binding of the selected render pipeline. */
public final class GameAtlasInputs {
    public static final String UNIFORM = "atlasSize";
    public enum Kind { UNBOUND, NON_ATLAS, TRACKED_ATLAS }

    public record Binding(Kind kind, String sampler, String atlas, int textureWidth, int textureHeight, long bindingFrame) {
        public Binding {
            Objects.requireNonNull(kind);
            if (kind == Kind.UNBOUND) {
                if (sampler != null || atlas != null || textureWidth != 0 || textureHeight != 0 || bindingFrame != 0)
                    throw new IllegalArgumentException("Unbound albedo has no texture or binding frame");
            } else if (!albedoSampler(sampler) || textureWidth <= 0 || textureHeight <= 0 || bindingFrame <= 0
                    || (kind == Kind.TRACKED_ATLAS ? atlas == null || atlas.isBlank() : atlas != null)) {
                throw new IllegalArgumentException("Invalid observed albedo texture binding");
            }
        }

        public UniformBlockWriter.IntValue value() {
            return kind == Kind.TRACKED_ATLAS ? UniformBlockWriter.ints(textureWidth, textureHeight)
                    : UniformBlockWriter.ints(0, 0);
        }
    }

    private static final Binding UNBOUND = new Binding(Kind.UNBOUND, null, null, 0, 0, 0);
    private static final Map<Object, Binding> bindings = new IdentityHashMap<>();
    private static Object activePipeline;
    private static Map<GpuTexture, String> atlasTextures;
    private static long renderFrame;
    private static String failure;

    private GameAtlasInputs() {}

    static void beginFrame(long frame) {
        renderFrame = frame;
        atlasTextures = null;
    }

    static void activate(Object pipeline) {
        if (activePipeline == pipeline) return;
        activePipeline = Objects.requireNonNull(pipeline);
        failure = null;
    }

    static void retire(Object pipeline) {
        bindings.remove(pipeline);
        if (activePipeline == pipeline) {
            activePipeline = null;
            atlasTextures = null;
            failure = null;
        }
    }

    static void reset() {
        bindings.clear();
        activePipeline = null;
        atlasTextures = null;
        failure = null;
    }

    /** Observe only successfully set, non-null base-texture bindings. Other samplers leave albedo intact. */
    public static void observe(String sampler, GpuTextureView view) {
        if (activePipeline == null || view == null || !albedoSampler(sampler)) return;
        RenderSystem.assertOnRenderThread();
        try {
            if (view.isClosed() || view.texture().isClosed()) throw new IllegalStateException("Albedo texture is closed");
            if (atlasTextures == null) {
                var current = new IdentityHashMap<GpuTexture, String>();
                Minecraft.getInstance().getAtlasManager().forEach((id, atlas) ->
                        current.put(Textures.image(atlas), atlas.location().toString()));
                atlasTextures = current;
            }
            var texture = view.texture();
            String atlas = atlasTextures.get(texture);
            // A mip view still identifies the underlying atlas and its full base extent.
            var binding = new Binding(atlas == null ? Kind.NON_ATLAS : Kind.TRACKED_ATLAS, sampler, atlas,
                    texture.getWidth(0), texture.getHeight(0), renderFrame);
            bindings.put(activePipeline, binding);
            failure = null;
        } catch (RuntimeException invalidBinding) {
            bindings.remove(activePipeline);
            failure = invalidBinding.toString();
        }
    }

    /** Call when the program binds, after any earlier draws have established its albedo. */
    public static Binding capture(Object pipeline) {
        RenderSystem.assertOnRenderThread();
        if (pipeline == null || pipeline != activePipeline || failure != null)
            throw new IllegalStateException("Current pipeline albedo is unavailable" + (failure == null ? "" : ": " + failure));
        return bindings.getOrDefault(pipeline, UNBOUND);
    }

    private static boolean albedoSampler(String sampler) {
        return "Sampler0".equals(sampler) || "u_BlockTex".equals(sampler);
    }
}
