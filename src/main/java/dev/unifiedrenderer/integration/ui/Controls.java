package dev.unifiedrenderer.integration.ui;

import dev.unifiedrenderer.integration.features.look.Look;
import dev.unifiedrenderer.settings.Kind;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;

import java.util.function.DoubleConsumer;
import java.util.function.DoubleSupplier;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/** What stands at the right of a line. The name stands at its left, but belongs to the message, which a narrator reads. */
final class Controls {
    static final int HEIGHT = 20;
    private static final int TEXT = 0xFFFFFFFF, INACTIVE = 0xFFA0A0A0;

    private Controls() {}

    static String onOff(boolean on) { return on ? "ON" : "OFF"; }

    /** Goes to the next value, or with shift to the one before. */
    static class Choice extends AbstractButton {
        private final String label;
        private final Supplier<String> value;
        private final IntConsumer step;

        Choice(int width, String label, Supplier<String> value, IntConsumer step) {
            super(0, 0, width, HEIGHT, Component.empty());
            this.label = label;
            this.value = value;
            this.step = step;
            update();
        }

        void update() { setMessage(Component.literal(label + ": " + value.get())); }

        @Override public void onPress(InputWithModifiers input) {
            step.accept(input.hasShiftDown() ? -1 : 1);
            update();
        }

        @Override protected void extractContents(GuiGraphicsExtractor graphics) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
            extractDefaultSprite(graphics);
            String shown = value.get();
            int color = !active ? INACTIVE : shown.equals("ON") ? 0xFF80FF80 : shown.equals("OFF") ? 0xFFFF9090 : TEXT;
            centered(graphics, shown, getX(), getY(), getWidth(), color);
        }

        @Override protected void updateWidgetNarration(NarrationElementOutput output) { defaultButtonNarrationText(output); }
    }

    static final class Number extends AbstractSliderButton {
        private final String label;
        private final Kind kind;
        private final DoubleSupplier number;
        private final DoubleConsumer set;

        Number(int width, String label, Kind kind, DoubleSupplier number, DoubleConsumer set) {
            super(0, 0, width, HEIGHT, Component.empty(), part(kind, number.getAsDouble()));
            this.label = label;
            this.kind = kind;
            this.number = number;
            this.set = set;
            updateMessage();
        }

        private static double part(Kind kind, double number) { return Math.clamp((number - kind.least()) / (kind.most() - kind.least()), 0, 1); }
        private String shown() { return kind.text(number.getAsDouble()) + kind.unit(); }

        @Override protected void updateMessage() { setMessage(Component.literal(label + ": " + shown())); }
        @Override protected void applyValue() { set.accept(kind.least() + value * (kind.most() - kind.least())); }

        /** One step at a time with the arrow keys, not one pixel. */
        @Override public boolean keyPressed(net.minecraft.client.input.KeyEvent event) {
            if (!canChangeValue || !event.isLeft() && !event.isRight()) return super.keyPressed(event);
            setValue(part(kind, number.getAsDouble() + (event.isLeft() ? -kind.step() : kind.step())));
            return true;
        }

        @Override public void extractWidgetRenderState(GuiGraphicsExtractor graphics) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
            graphics.blitSprite(net.minecraft.client.gui.GuiPipeline.TEXTURED, sprite(isFocused() && !canChangeValue ? "widget/slider_highlighted" : "widget/slider"), getX(), getY(), getWidth(), getHeight());
            if (active) graphics.blitSprite(net.minecraft.client.gui.GuiPipeline.TEXTURED, sprite(isHovered() || canChangeValue ? "widget/slider_handle_highlighted" : "widget/slider_handle"),
                    getX() + (int) (value * (getWidth() - 8)), getY(), 8, getHeight());
            centered(graphics, shown(), getX(), getY(), getWidth(), active ? TEXT : INACTIVE);
            handleCursor(graphics);
        }
    }

    /** Shows the color and opens the place to choose it. */
    static final class Color extends Choice {
        private final IntSupplier color;

        Color(int width, String label, IntSupplier color, Runnable open) {
            super(width, label, () -> Kind.color(color.getAsInt()), step -> open.run());
            this.color = color;
        }

        @Override protected void extractContents(GuiGraphicsExtractor graphics) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
            super.extractContents(graphics);
            checked(graphics, getX() + 4, getY() + 4, 12, 12, color.getAsInt());
        }
    }

    /** A color on squares that show through it. */
    static void checked(GuiGraphicsExtractor graphics, int x, int y, int width, int height, int color) {
        Look.keep(1);
        for (int row = 0; row < height; row += 4) for (int column = 0; column < width; column += 4)
            graphics.fill(x + column, y + row, Math.min(x + column + 4, x + width), Math.min(y + row + 4, y + height), (row + column) / 4 % 2 == 0 ? 0xFFC0C0C0 : 0xFF808080);
        graphics.fill(x, y, x + width, y + height, color);
        graphics.outline(x - 1, y - 1, width + 2, height + 2, 0xFF000000);
        Look.keep(-1);
    }

    static Identifier sprite(String name) { return Identifier.withDefaultNamespace(name); }

    static void centered(GuiGraphicsExtractor graphics, String text, int x, int y, int width, int color) {
        var font = Minecraft.getInstance().font;
        String fits = font.width(text) <= width - 6 ? text : font.plainSubstrByWidth(text, width - 12) + "…";
        graphics.centeredText(font, fits, x + width / 2, y + (HEIGHT - 8) / 2, color);
    }
}
