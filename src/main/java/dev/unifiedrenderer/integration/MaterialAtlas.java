package dev.unifiedrenderer.integration;

import dev.unifiedrenderer.game.Textures;
import dev.unifiedrenderer.game.Gpu;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.unifiedrenderer.integration.MaterialTextures.Kind;
import dev.unifiedrenderer.integration.mixin.BlockAtlasSpritesAccessor;
import dev.unifiedrenderer.integration.mixin.MaterialAtlasAccess;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.texture.MissingTextureAtlasSprite;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * The normal or specular maps of one game atlas, every sprite at the place of its color. {@link #load} fills it in portions:
 * other threads decode, the render thread draws what is ready.
 */
final class MaterialAtlas implements AutoCloseable {
    private static final Logger LOGGER = LoggerFactory.getLogger("protium");
    /** Folder for pictures of every level, for a comparison with Iris. */
    private static final String DUMP = System.getProperty("unifiedrenderer.materialDump");
    /** Maps decoded at the same time; bounds the memory a pack with large pictures needs on its way to the GPU. */
    private static final int DECODING = 64;
    /** Drawn at once: about a frame's worth of copying. */
    private static final int BATCH_BYTES = 32 << 20;

    private record Found(TextureAtlasSprite color, Identifier file, Resource resource) {}

    /** A decoded map, scaled to its sprite. A still one comes as its one picture, an animated one as the levels of all its frames. */
    private record Decoded(TextureAtlasSprite color, Identifier file, List<NativeImage> levels, AnimationMetadataSection animation, boolean sameTiming) {
        void free() { levels.forEach(NativeImage::close); }
    }

    /** @param color the state of the colors when both run by the same timing, else null */
    private record Animation(MaterialAtlasAccess.Phase map, MaterialAtlasAccess.Phase color) {}

    private static final class Sprite extends TextureAtlasSprite {
        Sprite(Identifier name, SpriteContents contents, int width, int height, int x, int y, int padding) { super(name, contents, width, height, x, y, padding); }
    }

    /** Maps on their way from the resource pack, in the order of {@code maps}. */
    private final class Decoding {
        private final List<Found> maps;
        private final ArrayDeque<CompletableFuture<Decoded>> running = new ArrayDeque<>();
        private int next;

        Decoding(List<Found> maps) { this.maps = maps; }

        boolean done() { return running.isEmpty() && next == maps.size(); }

        /** What is ready of the next few maps; null when nothing is and the caller does not {@code wait}. */
        List<Decoded> take(int most, boolean wait) {
            var ready = new ArrayList<Decoded>();
            for (int taken = 0; taken < most; taken++) {
                while (next < maps.size() && running.size() < DECODING) {
                    var map = maps.get(next++);
                    running.add(CompletableFuture.supplyAsync(() -> decode(map, kind, labPbr, resources, levels), Util.backgroundExecutor()));
                }
                if (running.isEmpty() || !wait && !running.peek().isDone()) return taken == 0 ? null : ready;
                var map = running.poll().join();
                if (map != null) ready.add(map);
            }
            return ready;
        }

        void drop() {
            next = maps.size();
            running.forEach(map -> map.thenAccept(decoded -> { if (decoded != null) decoded.free(); }));
            running.clear();
        }
    }

    private final TextureAtlas colors, texture;
    private final Kind kind;
    private final boolean labPbr;
    private final ResourceManager resources;
    private final int width, height, levels, count, batch;
    private final Decoding animated, still;
    private final List<Animation> animations = new ArrayList<>();
    /** Animated files with one usable frame. */
    private final List<Decoded> unmoved = new ArrayList<>();
    private final Map<Identifier, TextureAtlasSprite> regions = new LinkedHashMap<>();
    private final Map<TextureAtlasSprite, TextureAtlasSprite> timed = new IdentityHashMap<>();
    private long spent;
    private boolean created;

    /** Without content before {@link #load}. Null when no sprite of the atlas has such a map. */
    static MaterialAtlas of(TextureAtlas colors, Kind kind, boolean labPbr, ResourceManager resources) {
        var found = new ArrayList<Found>();
        for (var sprite : ((BlockAtlasSpritesAccessor) colors).unifiedRenderer$terrainAtlasSprites()) {
            var file = kind.file(sprite.contents().name());
            resources.getResource(file).ifPresent(resource -> found.add(new Found(sprite, file, resource)));
        }
        return found.isEmpty() ? null : new MaterialAtlas(colors, kind, labPbr, resources, found);
    }

    private MaterialAtlas(TextureAtlas colors, Kind kind, boolean labPbr, ResourceManager resources, List<Found> found) {
        this.colors = colors;
        this.kind = kind;
        this.labPbr = labPbr;
        this.resources = resources;
        texture = Textures.atlas(colors.location().withPath(path -> path.replace(".png", "") + kind.suffix));
        var source = Textures.image(colors);
        width = source.getWidth(0);
        height = source.getHeight(0);
        levels = source.getMipLevels();
        count = found.size();
        var moving = new ArrayList<Found>();
        var resting = new ArrayList<Found>();
        for (var map : found) (animation(map.resource()) == null ? resting : moving).add(map);
        animated = new Decoding(moving);
        still = new Decoding(resting);
        long largest = resting.stream().map(map -> map.color().contents()).mapToLong(map -> 4L * map.width() * map.height()).max().orElse(4);
        batch = Math.clamp(BATCH_BYTES / largest, 1, DECODING);
    }

    /** Video memory of all levels. */
    long bytes() {
        long bytes = 0;
        for (int level = 0; level < levels; level++) bytes += 4L * Math.max(1, width >> level) * Math.max(1, height >> level);
        return bytes;
    }

    /**
     * Goes on for about {@code nanos}, or to the end when that is {@link Long#MAX_VALUE}.
     *
     * @return whether the atlas is complete
     */
    boolean load(long nanos) {
        long start = System.nanoTime();
        boolean wait = nanos == Long.MAX_VALUE, complete = false;
        while (!complete) {
            if (!animated.done()) {
                var maps = animated.take(DECODING, wait);
                if (maps == null) break;
                maps.forEach(this::addAnimated);
            } else if (!created) create();
            else if (!still.done()) {
                var maps = still.take(batch, wait);
                if (maps == null) break;
                draw(maps);
            } else {
                track(colors, timed);
                follow(true);
                complete = true;
            }
            if (System.nanoTime() - start >= nanos) break;
        }
        spent += System.nanoTime() - start;
        if (!complete) return false;
        LOGGER.info("Loaded {} {} maps for {} in {} ms", count, kind.sampler, colors.location(), spent / 1_000_000);
        dump();
        return true;
    }

    private void addAnimated(Decoded map) {
        if (map.animation() == null) {
            unmoved.add(map);
            return;
        }
        var contents = new SpriteContents(map.file(), new FrameSize(map.color().contents().width(), map.color().contents().height()),
                map.levels().getFirst(), Optional.of(map.animation()), List.of(), Optional.empty());
        ((MaterialAtlasAccess.Levels) contents).unifiedRenderer$setLevels(map.levels().toArray(NativeImage[]::new));
        var sprite = new Sprite(texture.location(), contents, width, height, map.color().getX(), map.color().getY(), padding(map.color(), width));
        regions.put(map.file(), sprite);
        if (map.sameTiming()) timed.put(sprite, map.color());
    }

    /** Creates the image with its animated sprites and draws the first still ones. */
    private void create() {
        // The game asks for a sprite of this name; the clear below removes its picture.
        int size = 1 << levels - 1;
        var missing = new SpriteContents(MissingTextureAtlasSprite.getLocation(), new FrameSize(size, size), new NativeImage(size, size, true));
        missing.increaseMipLevel(levels - 1);
        regions.put(MissingTextureAtlasSprite.getLocation(), new Sprite(texture.location(), missing, width, height, 0, 0, 0));
        created = true;
        texture.upload(new SpriteLoader.Preparations(width, height, levels - 1, regions.get(MissingTextureAtlasSprite.getLocation()), regions,
                CompletableFuture.completedFuture(null)));
        RenderSystem.getDevice().createCommandEncoder().clearColorTexture(Textures.image(texture), kind.color());
        draw(unmoved);
        unmoved.clear();
    }

    private void dump() {
        if (DUMP == null) return;
        try { Textures.dump(texture, java.nio.file.Files.createDirectories(java.nio.file.Path.of(DUMP))); }
        catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }

    private static int padding(TextureAtlasSprite sprite, int atlasWidth) { return Math.round(sprite.getU0() * atlasWidth) - sprite.getX(); }

    /** Null for a still picture or an unreadable description, which the decoder reports. */
    private static AnimationMetadataSection animation(Resource resource) {
        try { return resource.metadata().getSection(AnimationMetadataSection.TYPE).orElse(null); }
        catch (IOException | RuntimeException unreadable) { return null; }
    }

    /** Null when the picture cannot be used; the sprite then has the default material. */
    private static Decoded decode(Found map, Kind kind, boolean labPbr, ResourceManager resources, int levels) {
        try (var stream = map.resource().open(); var picture = NativeImage.read(stream)) {
            var animation = map.resource().metadata().getSection(AnimationMetadataSection.TYPE).orElse(null);
            int width = map.color().contents().width(), height = map.color().contents().height();
            var frame = animation == null ? new FrameSize(picture.getWidth(), picture.getHeight())
                    : animation.calculateFrameSize(picture.getWidth(), picture.getHeight());
            if (picture.getWidth() % frame.width() != 0 || picture.getHeight() % frame.height() != 0)
                throw new IOException("its size is no multiple of its frame size");
            var image = MaterialMips.scaled(new MaterialMips.Image(picture.getPixelsABGR(), picture.getWidth(), picture.getHeight()),
                    picture.getWidth() / frame.width() * width, picture.getHeight() / frame.height() * height);
            var out = new ArrayList<NativeImage>(levels);
            if (animation != null && moves(animation, image, width, height)) {
                for (int level = 0; level < levels; level++) {
                    if (level > 0) image = MaterialMips.half(image, labPbr && kind == Kind.SPECULAR);
                    out.add(image(image));
                }
                var color = resources.getResource(map.color().contents().name().withPath(Kind::colorFile)).orElse(null);
                return new Decoded(map.color(), map.file(), out, animation, color != null && animation.equals(animation(color)));
            }
            return new Decoded(map.color(), map.file(), List.of(image(MaterialMips.first(image, width, height))), null, false);
        } catch (IOException | RuntimeException failure) {
            LOGGER.warn("Material map {} is not used: {}", map.file(), failure.getMessage());
            return null;
        }
    }

    /** The game keeps a sprite with one frame still. */
    private static boolean moves(AnimationMetadataSection animation, MaterialMips.Image image, int width, int height) {
        int available = image.width() / width * (image.height() / height);
        return animation.frames().map(frames -> frames.stream().filter(frame -> frame.index() >= 0 && frame.index() < available
                && frame.timeOr(animation.defaultFrameTime()) > 0).count()).orElse((long) available) > 1;
    }

    private static NativeImage image(MaterialMips.Image pixels) {
        var image = new NativeImage(pixels.width(), pixels.height(), false);
        image.getPixelBytes().order(java.nio.ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(pixels.pixels());
        return image;
    }

    /**
     * Draws still maps into every level. As in Iris a smaller level takes one texel of the full picture per block instead of
     * an average. That texel lies on the border of two, where only the same draw decides like the reference does.
     */
    private void draw(List<Decoded> maps) {
        if (maps.isEmpty()) return;
        var device = RenderSystem.getDevice();
        var atlas = Textures.image(texture);
        int levels = atlas.getMipLevels(), width = atlas.getWidth(0), height = atlas.getHeight(0);
        int stride = Mth.roundToward(SpriteContents.UBO_SIZE, device.getDeviceInfo().limits().minUniformOffsetAlignment());
        var pictures = new ArrayList<GpuTextureView>(maps.size());
        var uniforms = MemoryUtil.memAlloc(maps.size() * levels * stride);
        try {
            for (int at = 0; at < maps.size(); at++) {
                var map = maps.get(at);
                try (var image = map.levels().getFirst()) {
                    map.color().uploadSpriteUbo(uniforms, at * levels * stride, levels - 1, width, height, stride);
                    var picture = device.createTexture(() -> "Material map", GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
                            atlas.getFormat(), image.getWidth(), image.getHeight(), 1, 1);
                    pictures.add(device.createTextureView(picture));
                    Textures.write(device.createCommandEncoder(), picture, image, 0, 0);
                }
            }
            var sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST);
            try (var buffer = device.createBuffer(() -> "Material sprites", GpuBuffer.USAGE_UNIFORM, uniforms)) {
                for (int level = 0; level < levels; level++)
                    try (var target = device.createTextureView(atlas, level, 1);
                         var pass = Gpu.pass(device.createCommandEncoder(), () -> "Material maps", target)) {
                        RenderSystem.bindDefaultUniforms(pass);
                        Gpu.pipeline(pass, RenderPipelines.ANIMATE_SPRITE_BLIT);
                        for (int at = 0; at < maps.size(); at++) {
                            Gpu.texture(pass, "Sprite", pictures.get(at), sampler);
                            pass.setUniform("SpriteAnimationInfo", buffer.slice((long) (at * levels + level) * stride, SpriteContents.UBO_SIZE));
                            pass.draw(6, 1, 0, 0);
                        }
                    }
            }
        } finally {
            MemoryUtil.memFree(uniforms);
            for (var picture : pictures) {
                picture.close();
                picture.texture().close();
            }
        }
    }

    /** Pairs the states of both atlases; each lists them in the order of its animated sprites. */
    private void track(TextureAtlas colors, Map<TextureAtlasSprite, TextureAtlasSprite> timed) {
        var colorStates = states(colors);
        states(texture).forEach((sprite, state) -> animations.add(new Animation(state, colorStates.get(timed.get(sprite)))));
    }

    private static Map<TextureAtlasSprite, MaterialAtlasAccess.Phase> states(TextureAtlas atlas) {
        var states = ((MaterialAtlasAccess) atlas).unifiedRenderer$states().iterator();
        var result = new LinkedHashMap<TextureAtlasSprite, MaterialAtlasAccess.Phase>();
        for (var sprite : ((BlockAtlasSpritesAccessor) atlas).unifiedRenderer$terrainAtlasSprites())
            if (sprite.isAnimated() && states.hasNext()) result.put(sprite, (MaterialAtlasAccess.Phase) states.next());
        return result;
    }

    /** @param reset draws every animation at the phase of its colors; otherwise those went on by one tick */
    void follow(boolean reset) {
        if (animations.isEmpty()) return;
        for (var animation : animations) {
            var map = animation.map();
            var color = animation.color();
            if (color != null) {
                map.unifiedRenderer$dirty(reset || map.unifiedRenderer$frame() != color.unifiedRenderer$frame());
                map.unifiedRenderer$frame(color.unifiedRenderer$frame());
                map.unifiedRenderer$subFrame(color.unifiedRenderer$subFrame());
            } else if (reset) {
                map.unifiedRenderer$frame(0);
                map.unifiedRenderer$subFrame(0);
                map.unifiedRenderer$dirty(true);
            } else ((SpriteContents.AnimationState) map).tick();
        }
        ((MaterialAtlasAccess) texture).unifiedRenderer$draw();
    }

    VulkanGpuTextureView view() { return (VulkanGpuTextureView) Textures.view(texture); }

    GpuTexture texture() { return Textures.image(texture); }

    @Override public void close() {
        animated.drop();
        still.drop();
        unmoved.forEach(Decoded::free);
        unmoved.clear();
        texture.close();
    }
}
