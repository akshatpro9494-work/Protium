package dev.unifiedrenderer.game;

import java.nio.file.Path;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.renderpearl.api.commands.CommandEncoder;
import com.mojang.renderpearl.api.textures.GpuSampler;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import dev.unifiedrenderer.integration.mixin.TextureManagerAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.ExternalTextureProvider;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureContents;
import net.minecraft.client.renderer.texture.TextureHandle;
import net.minecraft.client.renderer.texture.TextureProvider2d;
import net.minecraft.client.renderer.texture.TextureResources;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;

import java.io.IOException;
import java.util.function.Consumer;

/** The textures the game loads and keeps. See {@link Gpu}. */
public final class Textures {
    /** A texture of our own from a file of a resource pack. */
    public record Loaded(GpuTextureView view, AutoCloseable owner) {}

    private Textures() {}

    public static GpuTextureView view(TextureHandle texture) { return texture.textureView(); }
    public static GpuTextureView view(TextureAtlas atlas) { return atlas.getTexture().textureView(); }
    public static GpuSampler sampler(TextureHandle texture) { return texture.sampler(); }
    public static GpuSampler sampler(TextureAtlas atlas) { return atlas.getTexture().sampler(); }

    /** Null before the texture is loaded. */
    public static GpuTexture image(TextureAtlas atlas) {
        try { return atlas.getTexture().texture(); }
        catch (IllegalStateException unloaded) { return null; }
    }

    /** The texture the game keeps under a name, a file of a resource pack in most cases. */
    public static GpuTextureView view(Identifier name) { return view(Minecraft.getInstance().getTextureManager().getTexture(name)); }

    /** An atlas the game does not know. */
    public static TextureAtlas atlas(Identifier name) { return new TextureAtlas(Minecraft.getInstance().getTextureManager(), name); }

    public static void atlases(Consumer<TextureAtlas> each) { Minecraft.getInstance().getAtlasManager().forEach((name, atlas) -> each.accept(atlas)); }

    /** What the game made {@code image} from: an atlas, the {@link Identifier} of a file, or null for anything else. */
    public static Object origin(GpuTexture image) {
        var found = new Object[1];
        atlases(atlas -> { if (image(atlas) == image) found[0] = atlas; });
        if (found[0] != null) return found[0];
        for (var texture : ((TextureManagerAccess) Minecraft.getInstance().getTextureManager()).unifiedRenderer$textures().entrySet()) {
            var entry = (TextureManagerAccess.Entry) texture.getValue();
            var current = entry.unifiedRenderer$current();
            if (current != null && current.textureView().texture() == image) return entry.unifiedRenderer$provider() instanceof TextureProvider2d ? texture.getKey() : null;
        }
        return null;
    }

    public static Loaded load(ResourceManager resources, Identifier file) throws IOException {
        try (var contents = TextureContents.load(resources, file)) {
            var texture = TextureProvider2d.INSTANCE.createTexture(contents, file);
            return new Loaded(texture.textureView(), texture::close);
        }
    }

    /** Gives the game a picture under a name of ours. The picture belongs to the game then. */
    public static void add(Identifier name, String label, NativeImage image) {
        try (image) {
            Minecraft.getInstance().getTextureManager().registerProvider(name, new ExternalTextureProvider(TextureResources.from2dImage(() -> label, image)));
        }
    }

    /** Writes a whole picture to one place of a texture. */
    public static void write(CommandEncoder encoder, GpuTexture to, NativeImage from, int x, int y) {
        encoder.writeToTexture(to, from.getPixelBytes(), 0, 0, x, y, from.getWidth(), from.getHeight());
    }

    public static void dump(TextureAtlas atlas, Path folder) throws IOException { atlas.getTexture().dumpContents(atlas.location(), folder); }
}
