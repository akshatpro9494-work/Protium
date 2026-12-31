package dev.unifiedrenderer.integration.features.combat;

import dev.unifiedrenderer.game.Textures;
import com.mojang.blaze3d.platform.NativeImage;
import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.mixin.features.GuiGraphicsAccess;
import dev.unifiedrenderer.integration.mixin.features.SpriteImageAccess;
import dev.unifiedrenderer.settings.Setting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Mth;
import net.minecraft.util.Util;
import net.minecraft.world.entity.player.Player;

import java.util.Locale;

/**
 * What hunger, effects and the held item will do, on the game's own health and hunger bars. What the held item does pulses; what
 * happens anyway is faint. Harm empties hearts, and saturation is a golden line around the hunger.
 */
public final class Bars {
    private static final Identifier HEART = sprite("heart/full"), HARDCORE = sprite("heart/hardcore_full"), EMPTY = sprite("heart/container"), GOLDEN = sprite("heart/absorbing_full"),
            FOOD = sprite("food_full"), FOOD_HALF = sprite("food_half"), FOOD_EMPTY = sprite("food_empty"), OUTLINE = Identifier.fromNamespaceAndPath("protium", "saturation");
    private static final int SIZE = 9, STEP = 8, LEFT_HALF = 5, IN_ROW = 10, FULL = 20;
    private static final int GOLD = 0xFFD830, GREEN = 0x80FF80, RED = 0xFF7070, WHITE = 0xFFFFFF;
    private static final float FAINT = .4f;

    private static Forecasts forecasts = new Forecasts();
    /** Where the game put its hearts in this frame, since they shake and jump. */
    private static int[] hearts = new int[64];
    private static int count;
    private static TextureAtlasSprite outlined;

    private Bars() {}

    private static Identifier sprite(String name) { return Identifier.withDefaultNamespace("hud/" + name); }
    private static boolean health() { return Features.on(Setting.COMBAT) && (Setting.COMBAT_HEALING.on() || Setting.COMBAT_HARM.on()); }

    public static void begin() { count = 0; }

    public static void left() { forecasts = new Forecasts(); }

    /** The game draws the last heart first. */
    public static void heart(int x, int y) {
        if (!health()) return;
        if (count + 2 > hearts.length) hearts = java.util.Arrays.copyOf(hearts, count * 2);
        hearts[count++] = x;
        hearts[count++] = y;
    }

    /** @param health in points, as shown */
    public static void hearts(GuiGraphicsExtractor graphics, Player player, int left, int top, int health) {
        if (!health()) return;
        forecasts.update(player);
        boolean healing = Setting.COMBAT_HEALING.on(), harm = Setting.COMBAT_HARM.on();
        HealthForecast now = forecasts.now, item = forecasts.item;
        int most = Mth.ceil(player.getMaxHealth());
        var heart = player.level().getLevelData().isHardcore() ? HARDCORE : HEART;
        float pulse = pulse();
        if (healing) {
            int with = after(health, item.healing(), most);
            points(graphics, heart, health, with, pulse);
            points(graphics, heart, with, after(with, now.healing(), most), FAINT);
        }
        if (harm) {
            int without = after(health, -now.harm(), most);
            points(graphics, EMPTY, without, health, FAINT + .2f);
            points(graphics, EMPTY, after(without, -item.harm(), most), without, pulse);
        }
        // What has no place on the bar stands beside it.
        int x = left - 3;
        boolean numbers = Setting.COMBAT_NUMBERS.on();
        if (healing && item.absorption() > 0) {
            x = text(graphics, "+" + number(item.absorption() / 2), GOLD, x - SIZE - 1, top);
            graphics.blitSprite(net.minecraft.client.gui.GuiPipeline.TEXTURED, GOLDEN, left - 3 - SIZE, top, SIZE, SIZE);
            x -= 4;
        }
        if (!numbers) return;
        if (harm && item.perSecond() > 0) x = text(graphics, "-" + number(item.perSecond() / 2) + "/s", RED, x, top) - 4;
        else if (harm && item.harm() + now.harm() > 0) x = text(graphics, "-" + number((item.harm() + now.harm()) / 2), RED, x, top) - 4;
        if (healing && health < most && item.healing() + now.healing() > 0) x = text(graphics, "+" + number((item.healing() + now.healing()) / 2), GREEN, x, top) - 4;
        if (!item.nothing() && item.chance() < 1) text(graphics, Math.round(item.chance() * 100) + "%", WHITE, x, top);
    }

    private static int after(int health, float change, int most) { return Math.clamp(Math.round(Math.min(health + change, most)), 0, most); }

    /** Draws these half hearts, counted from the first. */
    private static void points(GuiGraphicsExtractor graphics, Identifier sprite, int from, int to, float strength) {
        for (int i = from / 2; i * 2 < to; i++) {
            int place = count - 2 * (i + 1);
            if (place < 0) return;
            int start = from > i * 2 ? LEFT_HALF : 0, end = to < i * 2 + 2 ? LEFT_HALF : SIZE;
            graphics.blitSprite(net.minecraft.client.gui.GuiPipeline.TEXTURED, sprite, SIZE, SIZE, start, 0, hearts[place] + start, hearts[place + 1], end - start, SIZE, alpha(WHITE, strength));
        }
    }

    /** @param right where the bar ends; it fills towards the left */
    public static void food(GuiGraphicsExtractor graphics, Player player, int top, int right) {
        if (!Features.on(Setting.COMBAT) || !Setting.COMBAT_SATURATION.on()) return;
        forecasts.update(player);
        int level = player.getFoodData().getFoodLevel(), then = level;
        float saturation = player.getFoodData().getSaturationLevel(), rich = saturation, pulse = pulse();
        var food = forecasts.food;
        if (food != null && (level < FULL || food.canAlwaysEat())) {
            then = Math.min(level + food.nutrition(), FULL);
            rich = Math.min(saturation + food.saturation(), then);
        }
        for (int i = level / 2; i * 2 < then; i++) graphics.blitSprite(net.minecraft.client.gui.GuiPipeline.TEXTURED, then == i * 2 + 1 ? FOOD_HALF : FOOD, right - i * STEP - SIZE, top, SIZE, SIZE, alpha(WHITE, pulse));
        if (rich <= 0) return;
        outline(graphics);
        for (int i = 0; i < IN_ROW && i * 2 < rich; i++) {
            int has = width(saturation, i), gets = width(rich, i), x = right - i * STEP;
            if (has > 0) line(graphics, x - has, top, SIZE - has, has, 1);
            if (gets > has) line(graphics, x - gets, top, SIZE - gets, gets - has, pulse);
        }
    }

    private static int width(float saturation, int icon) { return Math.round(Math.clamp((saturation - icon * 2) / 2, 0f, 1f) * SIZE); }

    private static void line(GuiGraphicsExtractor graphics, int x, int y, int from, int width, float strength) {
        graphics.blit(net.minecraft.client.gui.GuiPipeline.TEXTURED, OUTLINE, x, y, from, 0, width, SIZE, SIZE, SIZE, alpha(GOLD, strength));
    }

    /** Takes the outline from the hunger that the resource packs give the game, again after they change. */
    private static void outline(GuiGraphicsExtractor graphics) {
        var sprite = ((GuiGraphicsAccess) graphics).unifiedRenderer$sprites().getSprite(FOOD_EMPTY);
        if (sprite == outlined) return;
        outlined = sprite;
        var contents = sprite.contents();
        var from = ((SpriteImageAccess) contents).unifiedRenderer$image();
        int width = contents.width(), height = contents.height(), wide = Math.max(width / SIZE, 1);
        var image = new NativeImage(width, height, true);
        for (int y = 0; y < height; y++) for (int x = 0; x < width; x++) {
            boolean edge = there(from, x, y, width, height) && !(there(from, x - wide, y, width, height) && there(from, x + wide, y, width, height) && there(from, x, y - wide, width, height) && there(from, x, y + wide, width, height));
            image.setPixel(x, y, edge ? 0xFFFFFFFF : 0);
        }
        Textures.add(OUTLINE, "Saturation", image);
    }

    private static boolean there(NativeImage image, int x, int y, int width, int height) { return x >= 0 && y >= 0 && x < width && y < height && image.getPixel(x, y) >>> 24 > 127; }

    private static float pulse() { return .55f + .35f * Mth.sin(Util.getMillis() % 1000 / 1000f * Mth.TWO_PI); }
    private static int alpha(int color, float strength) { return Math.round(strength * 255) << 24 | color; }

    /** Ends at x; returns where it starts. */
    private static int text(GuiGraphicsExtractor graphics, String text, int color, int x, int y) {
        var font = Minecraft.getInstance().font;
        x -= font.width(text);
        graphics.text(font, text, x, y + 1, 0xFF000000 | color);
        return x;
    }

    private static String number(float value) {
        if (Float.isInfinite(value)) return "∞";
        String text = String.format(Locale.ROOT, "%.1f", value);
        return text.endsWith(".0") ? text.substring(0, text.length() - 2) : text;
    }
}
