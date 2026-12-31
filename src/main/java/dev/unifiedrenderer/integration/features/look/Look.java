package dev.unifiedrenderer.integration.features.look;

import com.mojang.blaze3d.platform.NativeImage;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.mixin.features.GuiGraphicsAccess;
import dev.unifiedrenderer.integration.mixin.features.GuiTextAccess;
import dev.unifiedrenderer.integration.mixin.features.WindowAccess;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.renderer.state.gui.GuiTextRenderState;
import net.minecraft.network.chat.TextColor;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;

import java.util.function.IntUnaryOperator;

/**
 * The light and the dark look of menus and of the screens in the game. It only works between the start and the end of a screen,
 * and only on what that screen draws after one of the recolored textures: other screens, and those of other mods, stay as they are.
 */
public final class Look {
    static final Identifier BUTTON = Identifier.withDefaultNamespace("widget/button");
    private static final int LIGHT = 1, SIMPLE = 1;
    private static final int LIGHT_GREY = 0xFFB2B4B7, BLACK = 0xFF000000, CLEAR = 0x30101418, SMOKE = 0x700A0B10, WHITE = 0xFFFFFF;

    /** @param background what lies behind the menus */
    record Colors(boolean dark, boolean glass, int background) {
        /** Whether it has a light ground with dark text on it. Light glass is clear, so its text is white. */
        boolean bright() { return !dark && !glass; }
    }

    private static final Surfaces surfaces = new Surfaces();
    private static Colors look;
    private static int seen = -1;
    /** While a screen is drawn; whether it has a recolored menu background or container; inside a button; and what has to keep its color. */
    private static boolean screen, menu, container, glass, pane;
    /** After the screen come the tooltips; whether this one has a light ground. */
    private static boolean tips, tip;
    private static int buttons, kept;
    private static ScreenRectangle clip;

    private Look() {}

    private static Colors chosen() {
        int choice = Features.ACTIVE ? Setting.INTERFACE_LOOK.whole() : 0;
        if (choice == 0) return null;
        boolean dark = choice != LIGHT, glass = Setting.INTERFACE_STYLE.whole() != SIMPLE;
        return new Colors(dark, glass, glass ? dark ? SMOKE : CLEAR : dark ? BLACK : LIGHT_GREY);
    }

    public static void begin(GuiGraphicsExtractor graphics) {
        if (seen != Settings.changes() || look != null) {
            var atlas = ((GuiGraphicsAccess) graphics).unifiedRenderer$sprites();
            var now = seen == Settings.changes() ? look : chosen();
            seen = Settings.changes();
            if (!java.util.Objects.equals(now, look) || look != null && surfaces.stale(atlas)) {
                look = now;
                surfaces.paint(Minecraft.getInstance(), atlas, now);
            }
        }
        screen = look != null;
        Glass.menu = pane = false;
        menu = container = glass = false;
        buttons = kept = 0;
        clip = null;
    }

    /** The tooltip comes after the screen. */
    public static void end() {
        screen = false;
        tips = look != null;
        tip = false;
    }

    public static void over() { tips = tip = false; }

    public static void loaded(Identifier texture, NativeImage image) { surfaces.loaded(texture, image, look); }

    /** Behind the simple style is nothing to see, and the glass needs what is behind it. */
    public static int blur(int chosen) { return look == null ? chosen : look.glass ? Math.max(chosen, 5) : 0; }

    /** The game blurs what is drawn so far, and the glass shows it. */
    public static void blurred() { if (screen && look.glass) glass = Glass.menu = true; }

    /** Before it is drawn at this place. */
    public static void texture(GuiGraphicsExtractor graphics, Identifier texture, int left, int top, int right, int bottom) {
        if (!screen || !surfaces.screen(texture)) return;
        var path = texture.getPath();
        if (path.endsWith("background.png")) menu = true;
        else if (!path.endsWith("separator.png")) {
            container = true;
            if (!look.glass) return;
            glass = true;
            if (path.endsWith("/recipe_book.png")) Glass.pane(graphics, left, top, right - left, bottom - top, look.dark, clip);
            else if (!pane && Minecraft.getInstance().gui.screen() instanceof AbstractContainerScreen<?> window) {
                // Some windows consist of several textures, but it is one glass.
                pane = true;
                var place = (WindowAccess) window;
                Glass.pane(graphics, place.unifiedRenderer$left(), place.unifiedRenderer$top(), place.unifiedRenderer$width(), place.unifiedRenderer$height(), look.dark, clip);
            }
        }
    }

    /** What the screen draws is cut off at this area; null for nothing. */
    public static void clip(ScreenRectangle area) { clip = area; }

    public static void button(int change) { buttons += change; }
    /** Colors that mean something, such as one to choose. */
    public static void keep(int change) { kept += change; }

    /** Draws a part of a menu as glass. False when it stays a texture. */
    public static boolean sprite(GuiGraphicsExtractor graphics, Identifier sprite, int x, int y, int width, int height, int color) {
        if (tips && look.bright() && sprite.getPath().equals("tooltip/background") && surfaces.sprite(sprite)) tip = true;
        if (screen && look.glass && sprite.getPath().startsWith("container/creative_inventory/tab_") && surfaces.sprite(sprite)) Glass.pane(graphics, x, y, width, height, look.dark, clip);
        if (!screen || !glass || !sprite.getPath().startsWith("widget/") || !surfaces.sprite(sprite)) return false;
        return Glass.draw(graphics, sprite.getPath().substring("widget/".length()), x, y, width, height, color, look.dark, clip);
    }

    /** A filled area. */
    public static int fill(int color) { return screen && menu && kept == 0 && look.bright() ? Tones.inverted(color) : color; }

    public static GuiTextRenderState text(GuiTextRenderState text) {
        if (!tip && (!screen || kept > 0)) return text;
        var from = (GuiTextAccess) (Object) text;
        int color = from.unifiedRenderer$color();
        boolean shadow = from.unifiedRenderer$shadow();
        if (!look.bright()) return container && !shadow ? with(text, from, Tones::onDark, look.glass) : menu ? with(text, from, Tones::dim, shadow) : text;
        if (tip || menu || buttons > 0) return with(text, from, Tones::onLight, false);
        // Labels such as those of the beacon, but not the white numbers on items.
        return container && shadow && (color & WHITE) != WHITE && Tones.light(color) > .8f ? with(text, from, Tones::onLight, false) : text;
    }

    private static GuiTextRenderState with(GuiTextRenderState text, GuiTextAccess from, IntUnaryOperator tone, boolean shadow) {
        var characters = from.unifiedRenderer$text();
        FormattedCharSequence changed = sink -> characters.accept((position, style, character) -> {
            var own = style.getColor();
            if (own != null) style = style.withColor(TextColor.fromRgb(tone.applyAsInt(own.getValue()) & WHITE));
            return sink.accept(position, style, character);
        });
        return new GuiTextRenderState(from.unifiedRenderer$font(), changed, text.pose, from.unifiedRenderer$x(), from.unifiedRenderer$y(), tone.applyAsInt(from.unifiedRenderer$color()), from.unifiedRenderer$background(), shadow, from.unifiedRenderer$empty(), text.scissor);
    }
}
