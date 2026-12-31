package dev.unifiedrenderer.integration.features.combat;

import dev.unifiedrenderer.integration.features.Features;
import dev.unifiedrenderer.integration.features.hud.Panels;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.AttackIndicatorStatus;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.HumanoidArm;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.List;

/** What the player wears and holds and how long it lasts: a plain list at the edge of the screen, or slots beside the hotbar. */
public final class Gear implements Panels.Panel {
    private static final EquipmentSlot[] ARMOR = {EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET}, HANDS = {EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND};
    private static final Identifier HOTBAR = Identifier.withDefaultNamespace("hud/hotbar");
    private static final int LIST = 0, OF_ALL = 1, PERCENT = 2;
    private static final int ABOVE = 9;
    private static final int ITEM = 16, GAP = 2, EVERY = 4, WHITE = 0xFFFFFFFF;
    private static final int BAR = 182, BAR_HEIGHT = 22, SLOT = 20, SIDE = 7, INDICATOR = 24;

    private record Row(ItemStack stack, String text, int color) {}

    private final List<Row> rows = new ArrayList<>();
    private int width, next, seen = -1;
    private Player of;
    private ItemStack held;

    @Override public Setting enabled() { return Setting.COMBAT; }
    @Override public Setting place() { return Setting.COMBAT_PLACE; }
    @Override public Setting scale() { return Setting.COMBAT_SCALE; }
    @Override public int width() { return width; }
    @Override public int height() { return rows.size() * ITEM; }

    @Override public void hidden(Minecraft mc) {
        of = null;
        held = null;
        rows.clear();
    }

    @Override public boolean prepare(Minecraft mc) {
        var player = mc.player;
        if (player.isSpectator() || Setting.COMBAT_STYLE.whole() != LIST) return false;
        if (player != of || player.tickCount >= next || seen != Settings.changes() || held != player.getMainHandItem()) {
            of = player;
            next = player.tickCount + EVERY;
            seen = Settings.changes();
            held = player.getMainHandItem();
            rows.clear();
            width = 0;
            if (Setting.COMBAT_ARMOR.on()) for (var slot : ARMOR) add(mc, player.getItemBySlot(slot));
            if (Setting.COMBAT_HANDS.on()) for (var slot : HANDS) add(mc, player.getItemBySlot(slot));
        }
        return !rows.isEmpty();
    }

    private void add(Minecraft mc, ItemStack stack) {
        if (stack.getMaxDamage() <= 0) return;
        String text = text(stack, true);
        rows.add(new Row(stack, text, color(stack)));
        width = Math.max(width, ITEM + (text.isEmpty() ? 0 : GAP + mc.font.width(text)));
    }

    /** @param room whether there is some for the whole durability */
    private static String text(ItemStack stack, boolean room) {
        int most = stack.getMaxDamage(), left = most - stack.getDamageValue(), value = Setting.COMBAT_VALUE.whole();
        if (most <= 0 || value > PERCENT) return "";
        if (stack.has(DataComponents.UNBREAKABLE)) return "∞";
        return value == PERCENT ? left * 100 / most + "%" : value == OF_ALL && room ? left + "/" + most : Integer.toString(left);
    }

    private static int color(ItemStack stack) { return stack.isDamaged() ? stack.getBarColor() | 0xFF000000 : WHITE; }

    @Override public void draw(GuiGraphicsExtractor graphics) {
        var font = Minecraft.getInstance().font;
        boolean right = Panels.right(this);
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            int y = i * ITEM, x = right ? width - ITEM : 0;
            graphics.item(row.stack, x, y);
            if (row.text.isEmpty()) graphics.itemDecorations(font, row.stack, x, y);
            else graphics.text(font, row.text, right ? x - GAP - font.width(row.text) : x + ITEM + GAP, y + 4, row.color);
        }
    }

    /** The armor in slots like those of the hotbar with the value above, on the side without the second hand. */
    public static void slots(GuiGraphicsExtractor graphics, Player player) {
        if (!Features.on(Setting.COMBAT) || Setting.COMBAT_STYLE.whole() == LIST || !Setting.COMBAT_ARMOR.on()) return;
        int pieces = 0;
        for (var slot : ARMOR) if (!player.getItemBySlot(slot).isEmpty()) pieces++;
        if (pieces == 0) return;
        var mc = Minecraft.getInstance();
        int wide = pieces * SLOT + 2, away = BAR / 2 + SIDE + (mc.options.attackIndicator().get() == AttackIndicatorStatus.HOTBAR ? INDICATOR : 0);
        int x = graphics.guiWidth() / 2 + (player.getMainArm() == HumanoidArm.RIGHT ? away : -away - wide), y = graphics.guiHeight() - BAR_HEIGHT;
        // The first slots of the hotbar and its end.
        graphics.blitSprite(net.minecraft.client.gui.GuiPipeline.TEXTURED, HOTBAR, BAR, BAR_HEIGHT, 0, 0, x, y, wide - 1, BAR_HEIGHT);
        graphics.blitSprite(net.minecraft.client.gui.GuiPipeline.TEXTURED, HOTBAR, BAR, BAR_HEIGHT, BAR - 1, 0, x + wide - 1, y, 1, BAR_HEIGHT);
        x += 3;
        for (var slot : ARMOR) {
            var stack = player.getItemBySlot(slot);
            if (stack.isEmpty()) continue;
            graphics.item(stack, x, y + 3);
            graphics.itemDecorations(mc.font, stack, x, y + 3);
            String text = text(stack, false);
            if (!text.isEmpty()) {
                // As large as the slot is wide.
                int width = mc.font.width(text);
                float scale = Math.min((SLOT - 1f) / width, 1);
                graphics.pose().pushMatrix();
                graphics.pose().translate(x + (ITEM - (width - 1) * scale) / 2, y - ABOVE * scale);
                graphics.pose().scale(scale, scale);
                graphics.text(mc.font, text, 0, 0, color(stack));
                graphics.pose().popMatrix();
            }
            x += SLOT;
        }
    }
}
