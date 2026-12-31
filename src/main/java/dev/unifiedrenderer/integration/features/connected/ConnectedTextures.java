package dev.unifiedrenderer.integration.features.connected;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.serialization.MapCodec;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.settings.Setting;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.renderer.block.BlockAndTintGetter;
import net.minecraft.client.renderer.block.BlockStateModelSet;
import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.renderer.texture.atlas.SpriteSource;
import net.minecraft.client.resources.metadata.animation.FrameSize;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.stream.IntStream;

/**
 * Connected and glowing textures: reads the rules of the resource packs when the block atlas is loaded, brings their tiles into
 * it, and gives each block of a new terrain section the model that fits its neighbors. Nothing of it runs per frame.
 */
public final class ConnectedTextures {
    static final Logger LOGGER = LoggerFactory.getLogger("protium");
    /** Continuity does the same, and twice would be wrong. */
    private static final boolean POSSIBLE = Features.ACTIVE && !FabricLoader.getInstance().isModLoaded("continuity");
    private static final String OWN = "protium";
    private static final List<String> COLORS = List.of("white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray", "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black");
    /** Above this size 47 tiles for each color of glass take too much memory, so five are put together from quarters. */
    private static final int LARGEST_WITH_ALL_TILES = 64;

    /** On the models of the blocks, so that rules and models always belong to the same loading of the resources. */
    public interface Models {
        Rules unifiedRenderer$rules();
    }

    private static volatile List<Rule> read = List.of();
    private static volatile String ending = Glow.USUAL;
    private static volatile Rules stitched;

    private ConnectedTextures() {}

    private static boolean connects() { return POSSIBLE && Setting.CONNECTED_TEXTURES.on(); }
    private static boolean glows() { return POSSIBLE && Setting.GLOWING_TEXTURES.on(); }

    /** Whether shader packs should leave out connected glass of their own. */
    public static boolean glassConnects() { return connects() && Setting.CONNECTED_GLASS.on(); }

    /** The settings that need the resources loaded again. */
    public static String choice() { return Setting.CONNECTED_TEXTURES.value() + Setting.GLOWING_TEXTURES.value() + Setting.CONNECTED_GLASS.value(); }

    /** The model of a block for its place in a terrain section. */
    public static BlockStateModel model(BlockStateModelSet models, BlockStateModel model, BlockAndTintGetter world, BlockPos position, BlockState state) {
        var rules = ((Models) models).unifiedRenderer$rules();
        if (rules == null) return model;
        var plan = rules.state(state, model);
        return plan == null ? model : ConnectedModel.at(model, rules, plan, models, world, position, state);
    }

    /** A section is built. */
    public static void done(BlockStateModelSet models) { if (((Models) models).unifiedRenderer$rules() != null) ConnectedModel.done(); }

    /** What the models that are made next follow. */
    public static Rules latest() { return stitched; }

    /** Brings the tiles into the atlas of the blocks. */
    public static SpriteSource tiles() {
        return new SpriteSource() {
            @Override public void run(ResourceManager resources, Output output) { load(resources, output); }
            @Override public MapCodec<? extends SpriteSource> codec() { throw new UnsupportedOperationException("Not from a file"); }
        };
    }

    private static void load(ResourceManager resources, SpriteSource.Output output) {
        read = List.of();
        ending = Glow.ending(resources);
        if (!connects()) return;
        var rules = files(resources);
        int fromPacks = rules.size();
        var wanted = new HashSet<String>();
        for (var rule : rules) for (String tile : rule.tiles()) if (!tile.startsWith("<") && !tile.contains(":block/") && wanted.add(tile)) {
            add(resources, output, tile);
            if (glows()) add(resources, output, tile + ending);
        }
        if (Setting.CONNECTED_GLASS.on()) {
            glass(resources, output, rules, "glass", "glass", "glass_pane", "glass_pane_top");
            glass(resources, output, rules, "tinted_glass", "tinted_glass", null, null);
            for (String color : COLORS) glass(resources, output, rules, color + "_stained_glass", color + "_stained_glass", color + "_stained_glass_pane", color + "_stained_glass_pane_top");
            var shelf = own(resources, output, "bookshelf", Rule.Method.HORIZONTAL, 1);
            if (shelf != null) rules.add(Rule.own("bookshelf", Rule.Method.HORIZONTAL, "bookshelf", "minecraft:block/bookshelf", shelf, Rule.SIDES));
        }
        read = rules;
        LOGGER.info("Connected textures: {} rules of resource packs with {} tiles, and {} of the mod", fromPacks, wanted.size(), rules.size() - fromPacks);
    }

    private static void add(ResourceManager resources, SpriteSource.Output output, String texture) {
        var id = Identifier.tryParse(texture);
        if (id == null) return;
        resources.getResource(id.withPath(Rule::fileOf)).ifPresent(file -> output.add(id, file));
    }

    /** All rules, first those that count first: for textures before those for blocks, the heavier, the higher pack, the name. */
    private static List<Rule> files(ResourceManager resources) {
        var packs = new ArrayList<String>();
        resources.listPacks().forEach(pack -> packs.add(pack.packId()));
        record Found(Rule rule, int pack) {}
        var found = new ArrayList<Found>();
        for (String folder : new String[]{"optifine/ctm", "mcpatcher/ctm"}) resources.listResources(folder, file -> file.getPath().endsWith(".properties")).forEach((file, resource) -> {
            var text = new Properties();
            try (var reader = resource.openAsReader()) {
                text.load(reader);
            } catch (IOException | IllegalArgumentException unreadable) {
                LOGGER.warn("{} cannot be read: {}", file, unreadable.toString());
                return;
            }
            var rule = Rule.read(file.toString(), text, problem -> LOGGER.warn("{} is left out: {}", file, problem));
            if (rule != null && fits(resources, rule)) found.add(new Found(rule, packs.indexOf(resource.sourcePackId())));
        });
        found.sort(Comparator.comparing((Found some) -> some.rule.textures().isEmpty()).thenComparing(some -> -some.rule.order()).thenComparing(some -> -some.pack).thenComparing(some -> some.rule.file()));
        var rules = new ArrayList<Rule>();
        for (var some : found) rules.add(some.rule);
        return rules;
    }

    /** A rule can ask that a texture comes from the game itself, or from a pack that it names. */
    private static boolean fits(ResourceManager resources, Rule rule) {
        if (rule.condition().isEmpty()) return true;
        var words = rule.condition().split("\\|");
        var file = Identifier.tryParse(words[0]);
        var resource = file == null ? Optional.<Resource>empty() : resources.getResource(file);
        String pack = words.length < 2 || words[1].equals("default") ? "vanilla" : words[1].equals("programmer_art") ? "programmer_art" : words[1];
        return resource.isPresent() && resource.get().sourcePackId().equals(pack);
    }

    private static void glass(ResourceManager resources, SpriteSource.Output output, List<Rule> rules, String texture, String block, String pane, String edge) {
        int size = size(resources, texture);
        if (size == 0) return;
        var method = size <= LARGEST_WITH_ALL_TILES ? Rule.Method.CONNECTED : Rule.Method.COMPACT;
        var tiles = own(resources, output, texture, method, 0);
        String from = "minecraft:block/" + texture;
        rules.add(Rule.own(texture, method, block, from, tiles, Rule.ALL));
        if (pane == null) return;
        rules.add(Rule.own(pane, method, pane, from, tiles, Rule.SIDES));
        rules.add(Rule.own(pane + "_edge", Rule.Method.PANE_EDGE, pane, "minecraft:block/" + edge, List.of(), 3));
    }

    private static Identifier file(String texture) { return Identifier.withDefaultNamespace("textures/block/" + texture + ".png"); }

    /** The width of a square texture that does not move, else 0. */
    private static int size(ResourceManager resources, String texture) {
        var file = resources.getResource(file(texture));
        if (file.isEmpty()) return 0;
        try (var picture = new DataInputStream(file.get().open())) {
            picture.skipNBytes(16);
            int width = picture.readInt();
            return width == picture.readInt() && width >= 8 ? width : 0;
        } catch (IOException unreadable) {
            return 0;
        }
    }

    /** @param frame how wide the frame is in parts of 16, or 0 to look for it */
    private static List<String> own(ResourceManager resources, SpriteSource.Output output, String texture, Rule.Method method, int frame) {
        int size = size(resources, texture);
        if (size == 0) return null;
        var file = resources.getResource(file(texture)).orElseThrow();
        // Read once for all of its tiles, by the thread that needs it first.
        var pixels = new Object() {
            private int[] all;

            synchronized int[] get() throws IOException {
                if (all == null) try (var stream = file.open(); var image = NativeImage.read(stream)) { all = image.getPixels(); }
                return all;
            }
        };
        return IntStream.range(0, method.tiles).mapToObj(tile -> {
            var name = Identifier.fromNamespaceAndPath(OWN, "connected/" + texture + "/" + tile);
            output.add(name, loader -> {
                try {
                    var from = pixels.get();
                    var made = OwnTiles.tile(from, size, frame == 0 ? OwnTiles.frame(from, size) : Math.max(1, size * frame / 16), OwnTiles.neighbors(method, tile));
                    var image = new NativeImage(size, size, false);
                    for (int y = 0; y < size; y++) for (int x = 0; x < size; x++) image.setPixel(x, y, made[y * size + x]);
                    return new SpriteContents(name, new FrameSize(size, size), image);
                } catch (IOException unreadable) {
                    LOGGER.warn("{} cannot be read: {}", texture, unreadable.toString());
                    return null;
                }
            });
            return name.toString();
        }).toList();
    }

    /** An atlas has its textures, and nothing uses them yet. */
    public static void stitched(Identifier atlas, Map<Identifier, TextureAtlasSprite> sprites) {
        boolean blocks = atlas.equals(TextureAtlas.LOCATION_BLOCKS);
        if (glows()) Glow.pair(sprites, ending);
        else Glow.none();
        if (!blocks) return;
        var ready = new ArrayList<Rules.Ready>();
        var missing = new LinkedHashMap<String, String>();
        for (var rule : read) {
            var tiles = new TextureAtlasSprite[rule.tiles().size()];
            for (int i = 0; i < tiles.length; i++) {
                String name = rule.tiles().get(i);
                if (name.startsWith("<")) continue;
                var id = Identifier.tryParse(name);
                tiles[i] = id == null ? null : sprites.get(id);
                if (tiles[i] == null) missing.putIfAbsent(rule.file(), name);
            }
            var one = new Rules.Ready(rule, tiles, sprites);
            if (one.useful()) ready.add(one);
        }
        if (!missing.isEmpty()) LOGGER.warn("Textures of {} connected texture rules are missing, such as {}", missing.size(), missing.entrySet().iterator().next());
        stitched = ready.isEmpty() ? null : new Rules(List.copyOf(ready));
        read = List.of();
    }
}
