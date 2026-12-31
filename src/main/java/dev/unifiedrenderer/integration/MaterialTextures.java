package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Textures;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.vulkan.Destroyable;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.shader.runtime.MaterialFormat;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.ResourceManager;
import org.joml.Vector4f;
import org.joml.Vector4fc;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;

/**
 * The normal and specular maps a resource pack supplies next to the game's textures, by the rules of Iris: files of the same
 * name ending in {@code _n} and {@code _s}. In play {@link #ready} loads those of the atlases in portions before the first
 * native frame; what is left loads when a program first draws with its texture. Kept until the resources are replaced,
 * whatever world or window the renderer serves.
 */
public final class MaterialTextures implements Destroyable {
    enum Kind {
        /** Straight up, fully lit, no depth. */
        NORMAL("normals", "_n", 127, 127, 255, 255),
        SPECULAR("specular", "_s", 0, 0, 0, 0);

        final String sampler, suffix;
        private final int red, green, blue, alpha;

        Kind(String sampler, String suffix, int red, int green, int blue, int alpha) {
            this.sampler = sampler;
            this.suffix = suffix;
            this.red = red;
            this.green = green;
            this.blue = blue;
            this.alpha = alpha;
        }

        /** What a texture without such a map has. */
        Vector4fc color() { return new Vector4f(red / 255f, green / 255f, blue / 255f, alpha / 255f); }
        int pixel() { return alpha << 24 | blue << 16 | green << 8 | red; }

        Identifier file(Identifier sprite) {
            return sprite.withPath(path -> path.startsWith("optifine/") || path.startsWith("mcpatcher/") ? path + suffix + ".png" : "textures/" + path + suffix + ".png");
        }

        static String colorFile(String sprite) { return "textures/" + sprite + ".png"; }

        static Optional<Kind> of(String sampler) {
            for (var kind : values()) if (kind.sampler.equals(sampler)) return Optional.of(kind);
            return Optional.empty();
        }
    }

    /** Maps of an atlas still to be loaded, and their atlas once begun. */
    private static final class Pending {
        final TextureAtlas colors;
        final Kind kind;
        MaterialAtlas atlas;

        Pending(TextureAtlas colors, Kind kind) {
            this.colors = colors;
            this.kind = kind;
        }
    }

    /** One map; the views stay as long as the texture they belong to. */
    private record Picture(VulkanGpuTextureView view, AutoCloseable owner, MaterialAtlas atlas) {}

    private static MaterialTextures current;
    /** Set when the maps had to make room; they stay out until the resources are replaced. */
    private static boolean crowded;

    private final org.lwjgl.vulkan.VkDevice device = RendererDiagnostics.borrowedVulkanDevice().vkDevice();
    private final NativeSamplers samplers = new NativeSamplers(device);
    private final ResourceManager resources = Minecraft.getInstance().getResourceManager();
    private final boolean labPbr = format(resources).isPresent();
    private final Map<GpuTexture, Picture[]> maps = new IdentityHashMap<>();
    private final Picture[] defaults = {plain(Kind.NORMAL), plain(Kind.SPECULAR)};

    /** Null before {@link #ready}. */
    private ArrayDeque<Pending> pending;
    private long reserve;

    private MaterialTextures() {}

    /**
     * Loads the maps of every atlas for about {@code nanos}.
     *
     * @param kinds   the maps the programs read
     * @param reserve video memory that must stay free for the renderer; maps that do not fit beside it are left out
     * @return whether nothing is left to load
     */
    static boolean ready(Set<Kind> kinds, long reserve, long nanos) {
        if (kinds.isEmpty() || crowded) return true;
        if (current == null) current = new MaterialTextures();
        return current.prepare(kinds, reserve, nanos);
    }

    /** Video memory of all maps. */
    static long bytes() {
        return current == null ? 0 : current.maps.values().stream().flatMap(Arrays::stream).filter(map -> map.atlas() != null).mapToLong(map -> map.atlas().bytes()).sum();
    }

    /** Gives the memory of the maps back, for a renderer that is retired and found no room. False when there was nothing to give. */
    static boolean makeRoom() {
        if (bytes() == 0) return false;
        release();
        crowded = true;
        LoggerFactory.getLogger("protium").warn("The video memory is full: normal and specular maps are left out until the resource packs are reloaded");
        PlayerNotice.show("The video memory is full: playing without normal and specular maps");
        return true;
    }

    static boolean supplies(String sampler) { return Kind.of(sampler).isPresent(); }

    /** The convention of the selected resource packs. */
    static Optional<MaterialFormat> format(ResourceManager resources) {
        return resources.getResource(Identifier.withDefaultNamespace(MaterialFormat.FILE)).flatMap(file -> {
            var properties = new Properties();
            try (var stream = file.open()) { properties.load(stream); }
            catch (IOException | IllegalArgumentException unreadable) {
                LoggerFactory.getLogger("protium").warn("{} is unreadable: {}", MaterialFormat.FILE, unreadable.getMessage());
                return Optional.empty();
            }
            return MaterialFormat.parse(properties);
        });
    }

    /** Whether {@code file} is a map of another texture that exists. */
    public static boolean belongsToColor(Identifier file, ResourceManager resources) {
        String path = file.getPath();
        int extension = path.lastIndexOf('.');
        if (extension < 0) return false;
        for (var kind : Kind.values())
            if (path.startsWith(kind.suffix, extension - kind.suffix.length()))
                return resources.getResource(file.withPath(path.substring(0, extension - kind.suffix.length()) + path.substring(extension))).isPresent();
        return false;
    }

    /**
     * Adds the maps a program samples, unless the pack replaced them with a picture of its own.
     *
     * @param color what the draw binds as its texture; null for the defaults
     */
    static void bind(Map<String, NativeGraphicsDescriptors.Resource> scope, List<NativeGraphicsBindings.Descriptor> descriptors, VulkanGpuTextureView color) {
        for (var descriptor : descriptors) {
            var kind = Kind.of(descriptor.name());
            if (kind.isEmpty() || scope.containsKey(descriptor.name())) continue;
            if (current == null) current = new MaterialTextures();
            scope.put(descriptor.name(), current.image(kind.get(), color));
        }
    }

    /** The animations of an atlas went on by one tick. */
    public static void moved(TextureAtlas atlas) {
        if (current == null) return;
        var maps = current.maps.get(Textures.image(atlas));
        if (maps != null) for (var map : maps) if (map.atlas() != null) map.atlas().follow(false);
    }

    /** Before the game replaces its resources and before the device goes. */
    static void release() {
        crowded = false;
        if (current == null) return;
        current.close();
        current = null;
    }

    private NativeGraphicsDescriptors.ImageResource image(Kind kind, VulkanGpuTextureView color) {
        var map = (color == null ? defaults : maps(color.texture()))[kind.ordinal()];
        // labPBR data in a specular map means nothing halfway between two texels or levels.
        long sampler = samplers.get(false, !(labPbr && kind == Kind.SPECULAR), false, map.view().mipLevels());
        return NativePackResources.image(device, map.view(), sampler, false);
    }

    private Picture[] maps(GpuTexture color) {
        var known = maps.get(color);
        if (known != null) return known;
        maps.entrySet().removeIf(entry -> {
            if (!entry.getKey().isClosed()) return false;
            close(entry.getValue());
            return true;
        });
        var loaded = crowded ? defaults : load(color);
        maps.put(color, loaded);
        return loaded;
    }

    private boolean prepare(Set<Kind> kinds, long reserve, long nanos) {
        long start = System.nanoTime();
        if (pending == null) {
            this.reserve = reserve;
            pending = new ArrayDeque<>();
            Textures.atlases(atlas -> {
                var image = Textures.image(atlas);
                if (image == null) return;
                // Settles this atlas: a draw never loads it again.
                maps.put(image, defaults.clone());
                for (var kind : kinds) pending.add(new Pending(atlas, kind));
            });
        }
        for (Pending next; (next = pending.peek()) != null; pending.remove()) {
            long left = nanos - (System.nanoTime() - start);
            if (left <= 0) return false;
            try {
                if (next.atlas == null) next.atlas = begin(next.colors, next.kind);
                if (next.atlas == null) continue;
                if (!next.atlas.load(left)) return false;
                maps.get(Textures.image(next.colors))[next.kind.ordinal()] = picture(next.atlas);
            } catch (RuntimeException failure) {
                unusable(next.colors, next.kind, next.atlas, failure);
            }
        }
        return true;
    }

    /** Null without such maps or without room for them. */
    private MaterialAtlas begin(TextureAtlas colors, Kind kind) {
        var atlas = MaterialAtlas.of(colors, kind, labPbr, resources);
        if (atlas == null || VideoMemory.fits(atlas.bytes() + reserve)) return atlas;
        LoggerFactory.getLogger("protium").warn("The {} maps of {} are left out: their {} MB do not fit into the video memory beside the renderer; the game uses {}",
                kind.sampler, colors.location(), atlas.bytes() >> 20, VideoMemory.describe());
        PlayerNotice.show("Too little video memory for every normal and specular map of the resource packs");
        atlas.close();
        return null;
    }

    private static Picture picture(MaterialAtlas atlas) { return new Picture(atlas.view(), atlas, atlas); }

    private static void unusable(TextureAtlas colors, Kind kind, MaterialAtlas atlas, RuntimeException failure) {
        if (atlas != null) atlas.close();
        LoggerFactory.getLogger("protium").error("The {} maps of {} are not used", kind.sampler, colors.location(), failure);
    }

    private Picture[] load(GpuTexture color) {
        var result = defaults.clone();
        var origin = Textures.origin(color);
        for (var kind : Kind.values()) {
            var map = origin instanceof TextureAtlas atlas ? atlas(atlas, kind) : origin instanceof Identifier file ? single(file, kind) : null;
            if (map != null) result[kind.ordinal()] = map;
        }
        return result;
    }

    private Picture atlas(TextureAtlas colors, Kind kind) {
        MaterialAtlas atlas = null;
        try {
            atlas = begin(colors, kind);
            if (atlas == null) return null;
            atlas.load(Long.MAX_VALUE);
            return picture(atlas);
        } catch (RuntimeException failure) {
            unusable(colors, kind, atlas, failure);
            return null;
        }
    }

    private Picture single(Identifier color, Kind kind) {
        String path = color.getPath();
        int extension = path.lastIndexOf('.');
        var file = color.withPath(extension < 0 ? path + kind.suffix : path.substring(0, extension) + kind.suffix + path.substring(extension));
        if (resources.getResource(file).isEmpty()) return null;
        try {
            var texture = Textures.load(resources, file);
            return new Picture((VulkanGpuTextureView) texture.view(), texture.owner(), null);
        } catch (IOException | RuntimeException failure) {
            LoggerFactory.getLogger("protium").warn("Material map {} is not used: {}", file, failure.getMessage());
            return null;
        }
    }

    private static Picture plain(Kind kind) {
        var frontend = RenderSystem.getDevice();
        var texture = frontend.createTexture("Unified default " + kind.sampler, GpuTexture.USAGE_TEXTURE_BINDING | GpuTexture.USAGE_COPY_DST,
                GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
        try (var image = new NativeImage(1, 1, false)) {
            image.setPixelABGR(0, 0, kind.pixel());
            Textures.write(frontend.createCommandEncoder(), texture, image, 0, 0);
        }
        var view = (VulkanGpuTextureView) frontend.createTextureView(texture);
        return new Picture(view, () -> { view.close(); texture.close(); }, null);
    }

    private void close(Picture[] owned) {
        for (int i = 0; i < owned.length; i++) if (owned[i] != defaults[i]) close(owned[i]);
    }

    private static void close(Picture map) {
        try { map.owner().close(); }
        catch (Exception failure) { throw new IllegalStateException("Could not release a material map", failure); }
    }

    private void close() {
        if (pending != null) for (var next : pending) if (next.atlas != null) next.atlas.close();
        maps.values().forEach(this::close);
        maps.clear();
        for (var map : defaults) close(map);
        RendererDiagnostics.borrowedVulkanDevice().createCommandEncoder().queueForDestroy(this);
    }

    @Override public void destroy() { samplers.destroy(); }
}
