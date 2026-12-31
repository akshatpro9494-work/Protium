package dev.unifiedrenderer.integration.ui;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarratedElementType;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;

/** Text at three quarters of the usual size, centered in a row of a list. */
public final class SmallNote extends AbstractWidget {
    private static final float SCALE = .75f;
    private final Font font;
    private final List<FormattedCharSequence> lines;
    private final int color;

    public SmallNote(Font font, int width, String text, int color) {
        super(0, 0, width, 20, Component.literal(text));
        this.font = font;
        this.color = color;
        lines = font.split(getMessage(), (int) (width / SCALE));
        active = false;
    }

    @Override protected void extractWidgetRenderState(GuiGraphicsExtractor graphics) { int mouseX = graphics.mouseX(), mouseY = graphics.mouseY();
        graphics.pose().pushMatrix();
        graphics.pose().translate(getX() + getWidth() / 2f, getY() + (getHeight() - lines.size() * font.lineHeight * SCALE) / 2);
        graphics.pose().scale(SCALE, SCALE);
        for (int i = 0; i < lines.size(); i++) graphics.centeredText(font, lines.get(i), 0, i * font.lineHeight, color);
        graphics.pose().popMatrix();
    }

    @Override protected void updateWidgetNarration(NarrationElementOutput output) { output.add(NarratedElementType.TITLE, getMessage()); }
}
