package dev.unifiedrenderer.integration.features.look;

import dev.unifiedrenderer.game.Textures;
import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import dev.unifiedrenderer.integration.mixin.features.SpriteImageAccess;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The game's interface textures in the chosen look, recolored in the video memory. The images that the game loaded stay as they
 * are, so another look needs no reload. What a resource pack brings stays, and with it all that belongs to the same screen.
 */
final class Surfaces {
    private static final String FOLDER = "textures/gui/", SPRITES = FOLDER + "sprites/", END = ".png", GAME = "vanilla", MENU = "menu";
    /** Signs that have to stand out from their ground. */
    private static final List<String> SIGNS = List.of("progress", "bubbles", "fuel_length", "error", "level_", "container/slot/", "slot_highlight", "bundle", "confirm", "cancel", "map", "locked", "redstone", "/pattern");

    enum Kind { SURFACE, BUTTON, INVERTED, BACKGROUND, TIP, TIP_FRAME, PANE, THIN, SMOKE }

    /** Which textures of the screens are recolored now. */
    private final Set<Identifier> screens = new HashSet<>();
    /** Sprites that differ from what the game loaded. */
    private final Map<Identifier, Kind> sprites = new HashMap<>();
    private Object loaded;

    boolean screen(Identifier texture) { return screens.contains(texture); }
    boolean sprite(Identifier sprite) { return sprites.containsKey(sprite); }

    /** Whether the game loaded its textures anew, which undoes all of this. */
    boolean stale(TextureAtlas atlas) { return loaded != atlas.getSprite(Look.BUTTON); }

    /** What this texture is for the look; null for everything that stays as it is. Without the folder and the ending. */
    static Kind kind(String path, boolean sprite, Look.Colors look) {
        var kind = kind(path, sprite, !look.bright());
        if (!look.glass() || kind == null) return kind;
        return switch (kind) {
            case SURFACE -> path.startsWith("container/") || path.startsWith("recipe_book") ? Kind.PANE : Kind.SMOKE;
            case BUTTON -> !look.dark() || path.endsWith("scroller_background") ? Kind.THIN : path.startsWith("recipe_book/") ? Kind.SMOKE : kind;
            default -> kind;
        };
    }

    private static Kind kind(String path, boolean sprite, boolean dark) {
        if (!sprite) {
            if (path.endsWith("menu_background") || path.endsWith("menu_list_background") || path.equals("tab_header_background")) return Kind.BACKGROUND;
            if (path.endsWith("_separator")) return dark ? null : Kind.INVERTED;
            return path.startsWith("container/") && !path.endsWith("gamemode_switcher") || path.equals("recipe_book") || path.equals("advancements/window") ? Kind.SURFACE : null;
        }
        if (path.startsWith("icon/")) return !dark && (path.contains("link") || path.endsWith("search")) ? Kind.INVERTED : null;
        if (path.equals("tooltip/background")) return Kind.TIP;
        if (path.equals("tooltip/frame")) return Kind.TIP_FRAME;
        if (path.equals("widget/scroller_background") || path.startsWith("widget/text_field")) return dark ? Kind.BUTTON : Kind.INVERTED;
        if (path.startsWith("recipe_book/button") || path.startsWith("container/") && path.contains("scroller")) return Kind.BUTTON;
        if (path.startsWith("widget/")) return path.contains("cross_button") || path.contains("locked_button") ? null : path.contains("scroller") || path.contains("tab") ? Kind.SURFACE : Kind.BUTTON;
        if (path.startsWith("container/") || path.startsWith("recipe_book/")) {
            for (var sign : SIGNS) if (path.contains(sign)) return null;
            return Kind.SURFACE;
        }
        return path.startsWith("advancements/tab_") || path.equals("popup/background") || path.startsWith("friends/background") || path.equals("social_interactions/background") ? Kind.SURFACE : null;
    }

    /** What has to have the same look: one container with its parts, or all menus. */
    static String group(String path) {
        var parts = path.split("/");
        if (parts[0].equals("tooltip")) return parts[0];
        if (parts.length > 1 && (parts[0].equals("container") || parts[0].equals("recipe_book") || parts[0].equals("advancements"))) return parts[0].equals("container") ? "container/" + parts[1] : parts[0];
        return MENU;
    }

    /** @param look null for the game's own */
    void paint(Minecraft mc, TextureAtlas atlas, Look.Colors look) {
        var before = new HashSet<>(sprites.keySet());
        boolean fresh = stale(atlas);
        loaded = atlas.getSprite(Look.BUTTON);
        // They are loaded again when somebody asks for them.
        for (var texture : screens) mc.getTextureManager().release(texture);
        screens.clear();
        sprites.clear();
        if (look != null) {
            var found = mc.getResourceManager().listResources("textures/gui", id -> id.getNamespace().equals(Identifier.DEFAULT_NAMESPACE) && id.getPath().endsWith(END));
            var foreign = new HashSet<String>();
            var own = new ArrayList<Identifier>();
            for (var each : found.entrySet()) {
                if (each.getValue().sourcePackId().equals(GAME)) own.add(each.getKey());
                else if (kind(path(each.getKey()), isSprite(each.getKey()), look) != null) foreign.add(group(path(each.getKey())));
            }
            for (var texture : own) {
                var path = path(texture);
                boolean sprite = isSprite(texture);
                var kind = kind(path, sprite, look);
                if (kind == null || foreign.contains(group(path))) continue;
                if (sprite) sprites.put(Identifier.withDefaultNamespace(path), kind);
                else {
                    screens.add(texture);
                    mc.getTextureManager().release(texture);
                }
            }
        }
        for (var each : sprites.entrySet()) upload(atlas, each.getKey(), each.getValue(), look);
        if (!fresh) for (var id : before) if (!sprites.containsKey(id)) upload(atlas, id, null, look);
    }

    private static boolean isSprite(Identifier texture) { return texture.getPath().startsWith(SPRITES); }

    private static String path(Identifier texture) {
        var path = texture.getPath();
        return path.substring((isSprite(texture) ? SPRITES : FOLDER).length(), path.length() - END.length());
    }

    private static void upload(TextureAtlas atlas, Identifier id, Kind kind, Look.Colors look) {
        var sprite = atlas.getSprite(id);
        if (sprite == atlas.missingSprite() || sprite.isAnimated()) return;
        var image = ((SpriteImageAccess) sprite.contents()).unifiedRenderer$image();
        var encoder = RenderSystem.getDevice().createCommandEncoder();
        // The edge goes on around the sprite, as the game stitches it.
        int edge = Math.round(sprite.getU0() * Textures.image(atlas).getWidth(0)) - sprite.getX();
        try (var changed = new NativeImage(image.getWidth() + 2 * edge, image.getHeight() + 2 * edge, false)) {
            for (int y = 0; y < changed.getHeight(); y++) for (int x = 0; x < changed.getWidth(); x++)
                changed.setPixel(x, y, image.getPixel(Math.clamp(x - edge, 0, image.getWidth() - 1), Math.clamp(y - edge, 0, image.getHeight() - 1)));
            if (kind != null) recolor(changed, kind, look);
            Textures.write(encoder, Textures.image(atlas), changed, sprite.getX(), sprite.getY());
        }
    }

    /** A texture that was just loaded from its file. */
    void loaded(Identifier texture, NativeImage image, Look.Colors look) {
        if (look != null && screens.contains(texture)) recolor(image, kind(path(texture), false, look), look);
    }

    private static void recolor(NativeImage image, Kind kind, Look.Colors look) {
        if (kind == Kind.PANE) removeOutline(image);
        for (int y = 0; y < image.getHeight(); y++) for (int x = 0; x < image.getWidth(); x++) {
            int color = image.getPixel(x, y);
            image.setPixel(x, y, switch (kind) {
                case SURFACE -> Tones.surface(color, !look.bright(), false);
                case BUTTON -> Tones.surface(color, !look.bright(), true);
                case INVERTED -> Tones.inverted(color);
                case BACKGROUND -> look.background();
                case TIP -> color & 0xFF000000 | (look.bright() ? 0xD4D4D4 : 0x161616);
                case TIP_FRAME -> color >>> 24 == 0 ? color : look.bright() ? 0xFF808080 : 0xFF505050;
                case PANE -> Tones.glass(color);
                case THIN -> Tones.thin(color);
                case SMOKE -> Tones.smoke(color);
            });
        }
    }

    /** The black line around a window; glass has a rim of its own. */
    private static void removeOutline(NativeImage image) {
        int width = image.getWidth(), height = image.getHeight();
        var outside = new boolean[width * height];
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) outside[y * width + x] = image.getPixel(x, y) >>> 24 == 0;
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            if (outside[y * width + x] || Tones.light(image.getPixel(x, y)) > .1f) continue;
            if (x == 0 || y == 0 || x == width - 1 || y == height - 1 || outside[y * width + x - 1] || outside[y * width + x + 1] || outside[(y - 1) * width + x] || outside[(y + 1) * width + x]) image.setPixel(x, y, 0);
        }
    }
}
