package dev.unifiedrenderer.integration.features;

import dev.unifiedrenderer.settings.Setting;
import dev.unifiedrenderer.settings.Settings;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.renderer.pipeline.RenderPipelines;

/** Draws the chosen crosshair in pixels of the monitor, so that it is sharp and exactly in the middle at every interface scale. */
public final class Crosshair {
    private static int[] boxes = {};
    private static int seen = -1, width, height;

    private Crosshair() {}

    public static boolean own() { return Features.ACTIVE && Setting.CROSSHAIR.whole() != 0; }

    /** In the middle of the window. */
    public static void draw(GuiGraphicsExtractor graphics) {
        var window = Minecraft.getInstance().getWindow();
        draw(graphics, window.getWidth(), window.getHeight(), 0, 0);
    }

    /** In the middle of a part of the window, given in its pixels. */
    public static void draw(GuiGraphicsExtractor graphics, int width, int height, int left, int top) {
        if (seen != Settings.changes() || width != Crosshair.width || height != Crosshair.height) {
            seen = Settings.changes();
            Crosshair.width = width;
            Crosshair.height = height;
            boxes = CrosshairShape.boxes(Setting.CROSSHAIR.value(), Setting.CROSSHAIR_SIZE.whole(), Setting.CROSSHAIR_THICKNESS.whole(), Setting.CROSSHAIR_GAP.whole(), width, height);
        }
        boolean inverts = Setting.CROSSHAIR_INVERTS.on();
        int color = inverts ? 0xFFFFFFFF : Setting.CROSSHAIR_COLOR.whole();
        float pixel = 1f / Minecraft.getInstance().getWindow().getGuiScale();
        graphics.pose().pushMatrix();
        graphics.pose().scale(pixel, pixel);
        graphics.pose().translate(left, top);
        for (int i = 0; i < boxes.length; i += 4)
            graphics.fill(inverts ? net.minecraft.client.gui.GuiPipeline.INVERT : net.minecraft.client.gui.GuiPipeline.DEFAULT, boxes[i], boxes[i + 1], boxes[i + 2], boxes[i + 3], color);
        graphics.pose().popMatrix();
    }
}
