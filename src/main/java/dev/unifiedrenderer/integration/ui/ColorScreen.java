package dev.unifiedrenderer.integration.ui;

import dev.unifiedrenderer.integration.features.look.Look;
import dev.unifiedrenderer.settings.Kind;
import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;

/** Chooses a color with the mouse or as a code. It counts while it is chosen, so its effect can be seen behind. */
final class ColorScreen extends Screen {
    private static final int SIDE = 120, BAR = 14, ROOM = 8;
    private final Screen last;
    private final Setting setting;
    private float hue, saturation, brightness, opacity;
    /** Exactly as typed: the way over the marks would round it. */
    private int color;
    private EditBox code;
    private boolean writing;

    ColorScreen(Screen last, String label, Setting setting) {
        super(Component.literal(label));
        this.last = last;
        this.setting = setting;
        take(setting.whole());
    }

    private void take(int color) {
        this.color = color;
        float[] parts = java.awt.Color.RGBtoHSB(color >> 16 & 255, color >> 8 & 255, color & 255, null);
        // Grey has no hue and black no saturation; the marks stay where they were.
        if (parts[1] > 0) hue = parts[0];
        if (parts[2] > 0) saturation = parts[1];
        brightness = parts[2];
        opacity = (color >>> 24) / 255f;
    }

    private void chosen() {
        color = Mth.hsvToRgb(Math.min(hue, .9999f), saturation, brightness) & 0xFFFFFF | Math.round(opacity * 255) << 24;
        Settings.set(setting, Kind.color(color));
        writing = true;
        code.setValue(Kind.color(color));
        writing = false;
    }

    @Override protected void init() {
        int x = (width - SIDE - 2 * (BAR + ROOM)) / 2, y = Math.max(28, height / 2 - 95);
        addRenderableWidget(new Area(x, y, SIDE, SIDE, "Saturation and brightness") {
            @Override void draw(GuiGraphicsExtractor graphics) {
                for (int column = 0; column < SIDE; column += 2)
                    graphics.fillGradient(getX() + column, getY(), getX() + column + 2, getY() + SIDE, Mth.hsvToRgb(Math.min(hue, .9999f), (float) column / SIDE, 1) | 0xFF000000, 0xFF000000);
                int markX = getX() + Math.round(saturation * (SIDE - 1)), markY = getY() + Math.round((1 - brightness) * (SIDE - 1));
                graphics.outline(markX - 3, markY - 3, 7, 7, 0xFF000000);
                graphics.outline(markX - 2, markY - 2, 5, 5, 0xFFFFFFFF);
            }
            @Override void at(float across, float down) { saturation = across; brightness = 1 - down; }
        });
        addRenderableWidget(new Area(x + SIDE + ROOM, y, BAR, SIDE, "Hue") {
            @Override void draw(GuiGraphicsExtractor graphics) {
                for (int row = 0; row < SIDE; row++) graphics.fill(getX(), getY() + row, getX() + BAR, getY() + row + 1, Mth.hsvToRgb((float) row / SIDE, 1, 1) | 0xFF000000);
                mark(graphics, hue);
            }
            @Override void at(float across, float down) { hue = down; }
        });
        addRenderableWidget(new Area(x + SIDE + BAR + 2 * ROOM, y, BAR, SIDE, "Transparency") {
            @Override void draw(GuiGraphicsExtractor graphics) {
                Controls.checked(graphics, getX(), getY(), BAR, SIDE, 0);
                graphics.fillGradient(getX(), getY(), getX() + BAR, getY() + SIDE, color | 0xFF000000, color & 0xFFFFFF);
                mark(graphics, 1 - opacity);
            }
            @Override void at(float across, float down) { opacity = 1 - down; }
        });
        code = new EditBox(font, x, y + SIDE + ROOM, 80, 18, Component.literal("Color code"));
        code.setMaxLength(9);
        code.setValue(Kind.color(color));
        code.setResponder(text -> {
            if (writing) return;
            String digits = text.startsWith("#") ? text.substring(1) : text;
            // Six digits are a color without transparency.
            String full = "#" + (digits.length() == 6 ? "FF" : "") + digits;
            boolean usable = setting.accepts(full);
            code.setTextColor(usable ? 0xFFE0E0E0 : 0xFFFF7070);
            if (!usable) return;
            take((int) Long.parseLong(full.substring(1), 16));
            Settings.set(setting, Kind.color(color));
        });
        addRenderableWidget(code);
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, button -> onClose()).bounds(width / 2 - 75, y + SIDE + ROOM + 26, 150, 20).build());
    }

    @Override public void extractRenderState(GuiGraphicsExtractor graphics) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
        super.extractRenderState(graphics);
        graphics.centeredText(font, title, width / 2, code.getY() - SIDE - ROOM - 14, 0xFFFFFFFF);
        Controls.checked(graphics, code.getRight() + ROOM, code.getY(), SIDE + 2 * (BAR + ROOM) - 80 - ROOM, 18, color);
    }

    @Override public void onClose() { minecraft.gui.setScreen(last); }

    /** A field in which the place of the mouse is the value. */
    private abstract class Area extends AbstractWidget {
        Area(int x, int y, int width, int height, String name) { super(x, y, width, height, Component.literal(name)); }

        abstract void draw(GuiGraphicsExtractor graphics);
        abstract void at(float across, float down);

        void mark(GuiGraphicsExtractor graphics, float down) {
            int y = getY() + Math.round(down * (getHeight() - 1));
            graphics.outline(getX() - 2, y - 2, getWidth() + 4, 5, 0xFFFFFFFF);
        }

        private void take(MouseButtonEvent event) {
            at((float) Math.clamp((event.x() - getX()) / (getWidth() - 1), 0, 1), (float) Math.clamp((event.y() - getY()) / (getHeight() - 1), 0, 1));
            chosen();
        }

        @Override public void onClick(MouseButtonEvent event, boolean twice) { take(event); }
        @Override protected void onDrag(MouseButtonEvent event, double dx, double dy) { take(event); }
        @Override protected void extractWidgetRenderState(GuiGraphicsExtractor graphics) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
            graphics.outline(getX() - 1, getY() - 1, getWidth() + 2, getHeight() + 2, 0xFF000000);
            Look.keep(1);
            draw(graphics);
            Look.keep(-1);
        }
        @Override protected void updateWidgetNarration(NarrationElementOutput output) { output.add(NarratedElementType.TITLE, getMessage()); }
    }
}
